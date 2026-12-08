"""EXP007: validation-only postprocessing sweep, no training. Requires train_localisation_v3.py."""
import argparse, csv, json, math, zipfile
from pathlib import Path
import cv2
import numpy as np
import torch
from train_localisation_v3 import UNet, CachedBatches, to_device, metric, SIZE

THRESHOLDS=(.01,.025,.05,.075,.1,.15,.2,.3,.4,.5,.7,.9)
FACTORS=(1.5,1.75,2.,2.25,2.5,2.75,3.)
METHODS=('area','mass','confidence','center_weighted')
Y,X=np.ogrid[:SIZE,:SIZE]; DISK=(X-(SIZE-1)/2)**2+(Y-(SIZE-1)/2)**2<=(SIZE/2)**2
BASE=(.2,2.,'area')

def components(p,t):
    n,l,s,c=cv2.connectedComponentsWithStats(((p>=t)&DISK).astype(np.uint8),8)
    if n==1:return {}
    area=s[1:,4]; mass=np.bincount(l.ravel(),weights=p.ravel(),minlength=n)[1:]; mean=mass/area
    dist=np.linalg.norm(c[1:]-(SIZE-1)/2,axis=1)/(SIZE/2)
    scores=(area,mass,mean*np.sqrt(area),mass*np.exp(-2*dist**2))
    return {m:(l,s,1+int(np.argmax(q))) for m,q in zip(METHODS,scores)}

def measure(comp,g,fac):
    if comp is None:return (0,0,0,0.,0.,0.,0.,None,None)
    l,s,j=comp; x,y,w,h,area=map(int,s[j]); gx,gy,ref,count,gt=g
    hit=int(np.any(l[gy,gx]==j)); side=math.ceil(fac*max(w,h)); left=math.floor(x+w/2-side/2); top=math.floor(y+h/2-side/2)
    inside=(gx>=left)&(gx<left+side)&(gy>=top)&(gy<top+side); cov=float(inside.mean()); full=int(hit and inside.all()); useful=int(full and side<=SIZE and side<=4*ref)
    return (hit,full,useful,cov,side,ref/side if full else 0.,float(2*np.sum(l[gy,gx]==j)/(area+count)),(left,top,side),j)

def gtinfo(y):
    gy,gx=np.where(y); return gx,gy,max(np.ptp(gx)+1,np.ptp(gy)+1),len(gx),y

def write(path,rows):
    with path.open('w',newline='',encoding='utf-8-sig') as f:
        w=csv.DictWriter(f,fieldnames=list(rows[0])); w.writeheader(); w.writerows(rows)

def tile(x,y,p,key):
    t,f,m=key; cs=components(p,t); g=gtinfo(y); r=measure(cs.get(m),g,f); out=x.copy(); out=cv2.cvtColor(out,cv2.COLOR_RGB2BGR)
    contours,_=cv2.findContours(y.astype(np.uint8),cv2.RETR_EXTERNAL,cv2.CHAIN_APPROX_SIMPLE); cv2.drawContours(out,contours,-1,(0,255,0),1)
    if m in cs:
        l,_,j=cs[m]; contours,_=cv2.findContours((l==j).astype(np.uint8),cv2.RETR_EXTERNAL,cv2.CHAIN_APPROX_SIMPLE); cv2.drawContours(out,contours,-1,(255,160,0),1)
    if r[7]:
        a,b,s=r[7]; cv2.rectangle(out,(a,b),(a+s-1,b+s-1),(0,220,255),1)
    return out,r

def main():
    a=argparse.ArgumentParser(description=__doc__); a.add_argument('--data',default='localisation_dataset'); a.add_argument('--model',default='localisation_training_v2/best.pt'); a.add_argument('--out',default='exp007'); a.add_argument('--workers',type=int,default=8); a.add_argument('--batch',type=int,default=16); a.add_argument('--device',default='auto'); args=a.parse_args(); root=Path(args.data); out=Path(args.out); out.mkdir(exist_ok=True,parents=True)
    cv2.setNumThreads(1); torch.set_num_threads(4); dev=torch.device(('cuda' if torch.cuda.is_available() else 'cpu') if args.device=='auto' else args.device)
    with (root/'results.csv').open(encoding='utf-8-sig',newline='') as f: ids=[r['isic_id'] for r in csv.DictReader(f) if r['status']=='accepted' and r['split']=='validation']
    assert ids and len(ids)==len(set(ids)); model=UNet().to(dev); ck=torch.load(args.model,map_location=dev,weights_only=True); model.load_state_dict(ck['model']); model.eval(); cache=CachedBatches(root,ids,args.batch,args.workers)
    keys=[(t,f,m) for t in THRESHOLDS for m in METHODS for f in FACTORS]; sums=np.zeros((len(keys),7)); probs=[]; base_rows=[]; print('Validation only:',len(ids),'epoch',ck['epoch'],flush=True)
    with torch.inference_mode():
        for x,y,_ in cache:
            xx,yy=to_device(x,y,dev); probs.extend(model(xx).sigmoid().cpu().numpy()[:,0])
    for i,(ident,p) in enumerate(zip(ids,probs)):
        y=cache.y[i,0].numpy()>0; g=gtinfo(y); k=0
        for t in THRESHOLDS:
            cs=components(p,t)
            for m in METHODS:
                for f in FACTORS:
                    r=measure(cs.get(m),g,f); sums[k]+=r[:7]; k+=1
        old=metric(p,y,.2); new=measure(components(p,.2).get('area'),g,2.)
        assert (old['hit'],old['full'],old['useful'])==new[:3],ident
        base_rows.append(old)
        if (i+1)%100==0:print('Sweep:',i+1,'/',len(ids),flush=True)
    rows=[dict(threshold=t,factor=f,method=m,**dict(zip(('hit','full','useful','coverage','crop_side','crop_efficiency','dice'),s/len(ids)))) for (t,f,m),s in zip(keys,sums)]
    rows.sort(key=lambda r:(r['useful'],r['full'],r['crop_efficiency'],r['dice']),reverse=True); write(out/'sweep.csv',rows); best=rows[0]; key=(best['threshold'],best['factor'],best['method']); baseline=next(r for r in rows if (r['threshold'],r['factor'],r['method'])==BASE); details=[]; panels=[]
    for i,(ident,p) in enumerate(zip(ids,probs)):
        y=cache.y[i,0].numpy()>0; x=cache.x[i].numpy().transpose(1,2,0); g=gtinfo(y); r=measure(components(p,key[0]).get(key[2]),g,key[1]); old=base_rows[i]; details.append(dict(isic_id=ident,baseline_useful=old['useful'],hit=r[0],full=r[1],useful=r[2],coverage=r[3],crop_side=r[4],crop_efficiency=r[5],dice=r[6]))
        if not old['useful'] or not r[2]:
            b,_=tile(x,y,p,BASE); c,_=tile(x,y,p,key); raw=cv2.cvtColor(x,cv2.COLOR_RGB2BGR); panel=np.zeros((220,576,3),np.uint8); panel[28:]=np.hstack((raw,b,c)); cv2.putText(panel,f'{ident} | base {old["useful"]} -> best {r[2]}',(5,19),cv2.FONT_HERSHEY_SIMPLEX,.5,(255,255,255),1,cv2.LINE_AA); panels.append(panel)
    write(out/'predictions.csv',details)
    for i in range(0,len(panels),6): cv2.imwrite(str(out/f'failures_{i//6+1:02}.jpg'),np.vstack(panels[i:i+6]),[cv2.IMWRITE_JPEG_QUALITY,90])
    summary=dict(epoch=ck['epoch'],n=len(ids),baseline=baseline,best=best,configs=len(rows),recovered=sum(not r['baseline_useful'] and r['useful'] for r in details),new_failures=sum(r['baseline_useful'] and not r['useful'] for r in details),note='Validation tuning only; test untouched. Green=reference, blue=prediction, yellow=crop. Panels: original, baseline, best.')
    (out/'summary.json').write_text(json.dumps(summary,indent=2),encoding='utf-8'); print(json.dumps(summary,indent=2))
    with zipfile.ZipFile(out/'exp007_partage.zip','w',zipfile.ZIP_DEFLATED) as z:
        for f in out.iterdir():
            if f.suffix in ('.csv','.json','.jpg'):z.write(f,f.name)
if __name__=='__main__':main()
