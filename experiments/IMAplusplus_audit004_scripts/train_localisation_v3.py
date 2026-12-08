"""EXP006 V3 - RAM cache and batched augmentation; V2 checkpoint compatible."""
import argparse, csv, json, math, random, time, zipfile
from pathlib import Path
import cv2
import numpy as np
import torch
from torch import nn
from concurrent.futures import ThreadPoolExecutor
from torch.utils.data import Dataset, DataLoader

SIZE=192
THRESHOLDS=(0.2,0.3,0.4,0.5,0.6,0.7,0.8,0.9)

def block(a,b):
    return nn.Sequential(nn.Conv2d(a,b,3,padding=1,bias=False),nn.BatchNorm2d(b),nn.ReLU(inplace=True),nn.Conv2d(b,b,3,padding=1,bias=False),nn.BatchNorm2d(b),nn.ReLU(inplace=True))

class UNet(nn.Module):
    def __init__(self):
        super().__init__(); self.e1=block(3,12); self.e2=block(12,24); self.e3=block(24,48); self.mid=block(48,64); self.d3=block(112,48); self.d2=block(72,24); self.d1=block(36,12); self.out=nn.Conv2d(12,1,1); self.pool=nn.MaxPool2d(2)
    def forward(self,x):
        a=self.e1(x); b=self.e2(self.pool(a)); c=self.e3(self.pool(b)); d=self.mid(self.pool(c))
        def up(x,y): return torch.cat((nn.functional.interpolate(x,size=y.shape[-2:],mode='bilinear',align_corners=False),y),1)
        return self.out(self.d1(up(self.d2(up(self.d3(up(d,c)),b)),a)))

def seed_all(seed):
    random.seed(seed); np.random.seed(seed); torch.manual_seed(seed); cv2.setNumThreads(1)
    if torch.cuda.is_available(): torch.cuda.manual_seed_all(seed)

def worker_init(i):
    cv2.setNumThreads(1); np.random.seed(torch.initial_seed()%2**32); random.seed(torch.initial_seed())

def manifest(root):
    groups={k:[] for k in ('train','validation','test')}; seen=set()
    with (root/'results.csv').open(encoding='utf-8-sig',newline='') as f:
        for r in csv.DictReader(f):
            if r['status']!='accepted': continue
            ident=r['isic_id']; split=r['split']
            if ident in seen: raise ValueError(f'Duplicate: {ident}')
            seen.add(ident); groups[split].append(ident)
            for d in ('images','masks'):
                if not (root/d/(ident+'.png')).is_file(): raise FileNotFoundError(root/d/(ident+'.png'))
    if not all(groups.values()): raise ValueError('Empty split')
    return groups

class Images(Dataset):
    def __init__(self,root,ids,augment=False): self.root=root; self.ids=ids; self.augment=augment
    def __len__(self): return len(self.ids)
    def __getitem__(self,i):
        ident=self.ids[i]; x=cv2.imread(str(self.root/'images'/(ident+'.png')),cv2.IMREAD_COLOR); y=cv2.imread(str(self.root/'masks'/(ident+'.png')),cv2.IMREAD_GRAYSCALE)
        if x is None or y is None or x.shape!=(SIZE,SIZE,3) or y.shape!=(SIZE,SIZE) or not np.isin(y,[0,255]).all() or not y.any(): raise ValueError(f'Invalid pair {ident}')
        x=cv2.cvtColor(x,cv2.COLOR_BGR2RGB)
        if self.augment:
            mat=cv2.getRotationMatrix2D(((SIZE-1)/2,)*2,random.uniform(0,360),1)
            xx=cv2.warpAffine(x,mat,(SIZE,SIZE),flags=cv2.INTER_LINEAR); yy=cv2.warpAffine(y,mat,(SIZE,SIZE),flags=cv2.INTER_NEAREST)
            if yy.any(): x,y=xx,yy
            for axis in (0,1):
                if random.random()<.5: x=np.flip(x,axis); y=np.flip(y,axis)
        return torch.from_numpy(np.ascontiguousarray(x.transpose(2,0,1))).float()/255,torch.from_numpy(np.ascontiguousarray(y[None]>0)).float(),ident

class CachedBatches:
    """One CPU uint8 cache per split; threads only during initial decoding."""
    def __init__(self,root,ids,batch,workers,shuffle=False):
        self.ids=ids; self.batch=batch; self.shuffle=shuffle; self.epoch_seed=0
        self.x=torch.empty((len(ids),3,SIZE,SIZE),dtype=torch.uint8)
        self.y=torch.empty((len(ids),1,SIZE,SIZE),dtype=torch.uint8)
        def read(i):
            ident=ids[i]
            x=cv2.imread(str(root/'images'/(ident+'.png')),cv2.IMREAD_COLOR)
            y=cv2.imread(str(root/'masks'/(ident+'.png')),cv2.IMREAD_GRAYSCALE)
            if x is None or y is None or x.shape!=(SIZE,SIZE,3) or y.shape!=(SIZE,SIZE) or not np.isin(y,[0,255]).all() or not y.any(): raise ValueError(f'Invalid pair {ident}')
            self.x[i].numpy()[:]=cv2.cvtColor(x,cv2.COLOR_BGR2RGB).transpose(2,0,1)
            self.y[i,0].numpy()[:]=y
        with ThreadPoolExecutor(max_workers=max(1,workers)) as pool:
            for i,_ in enumerate(pool.map(read,range(len(ids))),1):
                if i%1000==0 or i==len(ids): print(f'Cache: {i}/{len(ids)}',flush=True)
    def __len__(self): return math.ceil(len(self.ids)/self.batch)
    def __iter__(self):
        order=torch.randperm(len(self.ids),generator=torch.Generator().manual_seed(self.epoch_seed)) if self.shuffle else torch.arange(len(self.ids))
        for ix in order.split(self.batch):
            yield self.x.index_select(0,ix),self.y.index_select(0,ix),[self.ids[i] for i in ix.tolist()]

def to_device(x,y,device):
    if device.type=='cuda':
        x=x.pin_memory(); y=y.pin_memory()
    return x.to(device,non_blocking=True).float().div_(255),y.to(device,non_blocking=True).float().div_(255)

def augment_batch(x,y):
    # Same angle/flip distribution as V2, shared geometry for image and mask.
    # PyTorch interpolation can differ slightly from OpenCV at boundaries.
    n=len(x); dev=x.device
    angle=torch.rand(n,device=dev)* (2*math.pi)
    c=angle.cos(); s=angle.sin(); fx=torch.where(torch.rand(n,device=dev)<.5,-1.,1.); fy=torch.where(torch.rand(n,device=dev)<.5,-1.,1.); zero=torch.zeros_like(c)
    theta=torch.stack((c*fx,-s*fy,zero,s*fx,c*fy,zero),dim=1).reshape(n,2,3)
    grid=nn.functional.affine_grid(theta,x.shape,align_corners=False)
    xx=nn.functional.grid_sample(x,grid,mode='bilinear',padding_mode='zeros',align_corners=False)
    yy=nn.functional.grid_sample(y,grid,mode='nearest',padding_mode='zeros',align_corners=False)
    valid=yy.flatten(1).any(1).view(n,1,1,1)
    return torch.where(valid,xx,x),torch.where(valid,yy,y)

def loss_fn(z,y):
    z=z.float(); p=z.sigmoid(); dims=(1,2,3); dice=(2*(p*y).sum(dims)+1e-6)/(p.sum(dims)+y.sum(dims)+1e-6)
    return .5*(1-dice.mean())+.5*nn.functional.binary_cross_entropy_with_logits(z,y)

def metric(p,y,t):
    pred=(p>=t).astype(np.uint8); yy,xx=np.ogrid[:SIZE,:SIZE]; pred[(xx-(SIZE-1)/2)**2+(yy-(SIZE-1)/2)**2>(SIZE/2)**2]=0; n,labels,stats,_=cv2.connectedComponentsWithStats(pred,connectivity=8); gt=y.astype(bool); count=int(gt.sum())
    if n<=1: return dict(hit=0,coverage=0.,full=0,useful=0,dice=0.,crop_side=0.,center_error=None,crop_efficiency=0.)
    j=1+int(np.argmax(stats[1:,cv2.CC_STAT_AREA])); x,b,w,h,area=map(int,stats[j]); chosen=labels==j; inter=int((chosen&gt).sum()); hit=int(inter>0)
    # Square crop centred on predicted bbox, side twice the largest dimension.
    # Coordinates may extend outside image: downstream must pad, not shift or stretch.
    side=2*max(w,h); cx=x+w/2; cy=b+h/2; left=math.floor(cx-side/2); top=math.floor(cy-side/2)
    gy,gx=np.where(gt); inside=(gx>=left)&(gx<left+side)&(gy>=top)&(gy<top+side); coverage=float(inside.mean()); full=int(hit and inside.all()); refside=max(int(gx.max()-gx.min()+1),int(gy.max()-gy.min()+1))
    return dict(hit=hit,coverage=coverage,full=full,useful=int(full and side<=SIZE and side<=4*refside),dice=2*inter/(area+count),crop_side=side,center_error=float(math.hypot(cx-(gx.min()+gx.max()+1)/2,cy-(gy.min()+gy.max()+1)/2)),crop_efficiency=refside/side if full else 0.)

def evaluate(model,loader,device,thresholds):
    model.eval(); rows=[]; total=0.; count=0
    with torch.inference_mode():
        for x,y,ids in loader:
            xx,yy=to_device(x,y,device); z=model(xx); total+=float(loss_fn(z,yy))*len(ids); count+=len(ids); ps=z.sigmoid().cpu().numpy()[:,0]; ys=y.numpy()[:,0]>0
            for ident,p,g in zip(ids,ps,ys):
                for t in thresholds: rows.append(dict(isic_id=ident,threshold=t,**metric(p,g,t)))
    summaries=[]
    for t in thresholds:
        rr=[r for r in rows if r['threshold']==t]; s={'threshold':t,'n':len(rr),'loss':total/count}
        for key in ('hit','coverage','full','useful','dice','crop_side','center_error','crop_efficiency'):
            vals=[r[key] for r in rr if r[key] is not None]; s[key]=float(np.mean(vals)) if vals else None
        summaries.append(s)
    return summaries,rows

def rank(s): return (s['useful'],s['full'],s['crop_efficiency'],s['dice'])
def write_csv(path,rows):
    with path.open('w',newline='',encoding='utf-8-sig') as f:
        w=csv.DictWriter(f,fieldnames=list(rows[0])); w.writeheader(); w.writerows(rows)
def save_json(path,obj): path.write_text(json.dumps(obj,indent=2),encoding='utf-8')
def atomic_save(obj,path):
    tmp=path.with_suffix('.tmp'); torch.save(obj,tmp); tmp.replace(path)

def main():
    p=argparse.ArgumentParser(description=__doc__); p.add_argument('--data',default='localisation_dataset'); p.add_argument('--out',default='localisation_training_v2'); p.add_argument('--workers',type=int,default=4); p.add_argument('--batch',type=int,default=16); p.add_argument('--epochs',type=int,default=100); p.add_argument('--patience',type=int,default=15); p.add_argument('--lr',type=float,default=.001); p.add_argument('--seed',type=int,default=23); p.add_argument('--device',default='auto'); p.add_argument('--resume',action='store_true'); p.add_argument('--no-augment',action='store_true'); p.add_argument('--test',action='store_true'); p.add_argument('--export',action='store_true'); a=p.parse_args()
    seed_all(a.seed); root=Path(a.data); out=Path(a.out); out.mkdir(parents=True,exist_ok=True); device=torch.device(('cuda' if torch.cuda.is_available() else 'cpu') if a.device=='auto' else a.device); torch.set_num_threads(min(8,max(1,torch.get_num_threads())))
    groups=manifest(root); print('Device:',device,' | Dataset:',{k:len(v) for k,v in groups.items()},flush=True); model=UNet().to(device); print('Parameters:',sum(p.numel() for p in model.parameters()),flush=True)
    caches={}
    def loader(split,augment=False,epoch=0):
        if split not in caches:
            print(f'Loading {split} in RAM (uint8, {a.workers} decoding threads)',flush=True)
            caches[split]=CachedBatches(root,groups[split],a.batch,a.workers,split=='train')
        caches[split].epoch_seed=a.seed+epoch
        return caches[split]
    if a.test or a.export:
        ck=torch.load(out/'best.pt',map_location=device,weights_only=True); model.load_state_dict(ck['model']); model.eval()
        if a.test:
            s,rows=evaluate(model,loader('test'),device,[ck['threshold']]); write_csv(out/'test_predictions.csv',rows); save_json(out/'test_summary.json',s[0]); print(json.dumps(s[0],indent=2))
        if a.export:
            torch.onnx.export(model,torch.zeros(1,3,SIZE,SIZE,device=device),str(out/'unet-localisation.onnx'),input_names=['image'],output_names=['logits'],opset_version=17,dynamo=False); print('ONNX exported; threshold:',ck['threshold'])
        share(out); return
    opt=torch.optim.AdamW(model.parameters(),lr=a.lr,weight_decay=1e-4); scheduler=torch.optim.lr_scheduler.ReduceLROnPlateau(opt,mode="max",factor=.5,patience=4,threshold=.001,threshold_mode="abs",min_lr=1e-6); start=1; history=[]; best=None; stale=0
    config=dict(version=2,optimizer="AdamW",weight_decay=1e-4,loss="0.5 Dice + 0.5 BCE",thresholds=list(THRESHOLDS),scheduler="plateau useful, factor 0.5, patience 4, min_lr 1e-6",seed=a.seed,batch=a.batch,lr=a.lr,augment=not a.no_augment,counts={k:len(v) for k,v in groups.items()},ids=groups)
    if a.resume:
        ck=torch.load(out/'last.pt',map_location=device,weights_only=True)
        if ck['config']!=config: raise ValueError('Resume configuration or dataset changed')
        model.load_state_dict(ck['model']); opt.load_state_dict(ck['optimizer']); scheduler.load_state_dict(ck['scheduler']); start=ck['epoch']+1; best=ck['best']; stale=ck['stale']; history=ck['history']
    elif (out/'last.pt').exists(): raise FileExistsError('Existing run: use --resume or another --out')
    # Keep V2 checkpoint config unchanged for resume compatibility.
    save_json(out/'runtime_v3.json',dict(cache='uint8 CPU',decode_threads=a.workers,augmentation='batched torch',device=str(device)))
    save_json(out/'config.json',{k:v for k,v in config.items() if k!='ids'}); val=loader('validation'); scaler=torch.amp.GradScaler('cuda',enabled=device.type=='cuda')
    if a.resume and 'scaler' in ck: scaler.load_state_dict(ck['scaler'])
    for epoch in range(start,a.epochs+1):
        seed_all(a.seed+epoch); model.train(); train=loader('train',not a.no_augment,epoch); acc=torch.zeros((),device=device); n=0; begin=time.time()
        for i,(x,y,_) in enumerate(train,1):
            x,y=to_device(x,y,device)
            if not a.no_augment: x,y=augment_batch(x,y)
            opt.zero_grad(set_to_none=True)
            with torch.autocast(device_type=device.type,enabled=device.type=='cuda'): z=model(x); loss=loss_fn(z,y)
            scaler.scale(loss).backward(); scaler.step(opt); scaler.update(); acc+=loss.detach()*len(x); n+=len(x)
            if i%50==0 or i==len(train): print(f'Epoch {epoch} | {i}/{len(train)} | loss {acc.item()/n:.4f}',flush=True)
        if device.type=='cuda': torch.cuda.synchronize()
        train_seconds=time.time()-begin; train_loss=acc.item()/n
        print(f'Training: {train_seconds:.1f}s | validation starting',flush=True)
        summaries,rows=evaluate(model,val,device,THRESHOLDS); chosen=max(summaries,key=rank); improved=best is None or rank(chosen)>rank(best)
        if improved:
            best=chosen; stale=0; atomic_save(dict(model=model.state_dict(),threshold=chosen['threshold'],epoch=epoch),out/'best.pt'); write_csv(out/'validation_best_predictions.csv',[r for r in rows if r['threshold']==chosen['threshold']]); save_json(out/'validation_best.json',dict(epoch=epoch,**chosen)); save_json(out/'validation_best_thresholds.json',summaries)
        else: stale+=1
        lr_used=opt.param_groups[0]["lr"]; scheduler.step(chosen["useful"]); next_lr=opt.param_groups[0]["lr"]; history.append(dict(epoch=epoch,train_loss=train_loss,lr=lr_used,next_lr=opt.param_groups[0]["lr"],**chosen,seconds=round(time.time()-begin,2),best=int(improved))); write_csv(out/'history.csv',history)
        print(f'Validation and metrics: {time.time()-begin-train_seconds:.1f}s',flush=True)
        atomic_save(dict(model=model.state_dict(),optimizer=opt.state_dict(),scheduler=scheduler.state_dict(),scaler=scaler.state_dict(),epoch=epoch,best=best,stale=stale,history=history,config=config),out/'last.pt')
        print(f'Epoch {epoch}: useful={chosen["useful"]:.2%} full={chosen["full"]:.2%} hit={chosen["hit"]:.2%} Dice={chosen["dice"]:.3f} threshold={chosen["threshold"]} | best={best["useful"]:.2%} | LR={next_lr:.2g} | {stale}/{a.patience}',flush=True); share(out)
        if stale>=a.patience: break
    print('Training finished. Test not accessed for evaluation. Best:',best)

def share(out):
    with zipfile.ZipFile(out/'training_partage.zip','w',zipfile.ZIP_DEFLATED) as z:
        for f in sorted(out.iterdir()):
            if f.suffix in ('.csv','.json'): z.write(f,f.name)

if __name__=='__main__': main()
