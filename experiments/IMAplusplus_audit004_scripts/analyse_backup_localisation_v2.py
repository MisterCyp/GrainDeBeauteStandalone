"""EXP008 local: analyse visuelle d'une sauvegarde Android, sans annotations."""
import argparse, csv, hashlib, json, math, sqlite3, tempfile, zipfile
from pathlib import Path
from contextlib import closing
import cv2
import numpy as np
import torch
from train_localisation_v3 import UNet, SIZE
from optimise_localisation_exp007 import components


def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--backup',default='grainbeaute_backup_20261203_2009.zip')
    p.add_argument('--model',default='localisation_training_v2/best.pt')
    p.add_argument('--out',default='exp008_backup')
    p.add_argument('--device',default='auto')
    a=p.parse_args(); out=Path(a.out); out.mkdir(parents=True,exist_ok=False)
    cv2.setNumThreads(1); torch.set_num_threads(4)
    dev=torch.device(('cuda' if torch.cuda.is_available() else 'cpu') if a.device=='auto' else a.device)
    ck=torch.load(a.model,map_location=dev,weights_only=True)
    if ck['epoch']!=29: raise ValueError('Checkpoint attendu: epoch 29')
    model=UNet().to(dev); model.load_state_dict(ck['model']); model.eval()
    rows=[]; panels=[]; errors=[]; seen=set()
    with zipfile.ZipFile(a.backup) as z, tempfile.TemporaryDirectory() as td:
        names=z.namelist(); dbs=[n for n in names if Path(n).name=='grainbeaute.db']
        if len(dbs)!=1: raise ValueError('Base grainbeaute.db absente ou ambigue')
        db=Path(td)/'grainbeaute.db'; db.write_bytes(z.read(dbs[0]))
        for suffix in ('-wal','-shm'):
            if dbs[0]+suffix in names: (Path(td)/('grainbeaute.db'+suffix)).write_bytes(z.read(dbs[0]+suffix))
        with closing(sqlite3.connect(db)) as con:
            captures=con.execute('SELECT id,moleId,croppedImagePath FROM captures ORDER BY moleId,id').fetchall()
        index={}
        for n in names:
            if Path(n).name.lower().startswith('cropped_'): index.setdefault(Path(n).name,[]).append(n)
        for ident,grain,path in captures:
            basename=str(path or '').replace('\\','/').split('/')[-1]; matches=index.get(basename,[])
            if len(matches)!=1: errors.append(dict(capture=ident,reason='missing or ambiguous crop',file=basename)); continue
            seen.add(matches[0]); raw=cv2.imdecode(np.frombuffer(z.read(matches[0]),np.uint8),cv2.IMREAD_UNCHANGED)
            if raw is None or raw.ndim!=3 or raw.shape[2]!=4 or raw.shape[0]!=raw.shape[1]:
                errors.append(dict(capture=ident,reason='expected square BGRA crop',file=basename)); continue
            h=raw.shape[0]; field=raw[...,3]>=128; bgr=raw[:,:,:3].copy(); bgr[~field]=0
            x=cv2.resize(cv2.cvtColor(bgr,cv2.COLOR_BGR2RGB),(SIZE,SIZE),interpolation=cv2.INTER_AREA)
            with torch.inference_mode(): prob=model(torch.from_numpy(x.transpose(2,0,1).copy())[None].to(dev).float()/255).sigmoid().cpu().numpy()[0,0]
            comp=components(prob,.025).get('center_weighted'); overlay=bgr.copy(); crop=None; rect=None
            row=dict(capture=ident,grain=grain,file=basename,native_size=h,detected=int(comp is not None),peak=float(prob.max()),left='',top='',side='',native_left='',native_top='',native_side='',padding_fraction='',status='no_component')
            if comp is not None:
                labels,stats,j=comp; bx,by,w,hh,area=map(int,stats[j]); side=math.ceil(2*max(w,hh)); left=math.floor(bx+w/2-side/2); top=math.floor(by+hh/2-side/2)
                scale=h/SIZE; l=math.floor(left*scale); t=math.floor(top*scale); ns=max(math.ceil((left+side)*scale)-l,math.ceil((top+side)*scale)-t)
                mask=cv2.resize((labels==j).astype(np.uint8),(h,h),interpolation=cv2.INTER_NEAREST)
                contours,_=cv2.findContours(mask,cv2.RETR_EXTERNAL,cv2.CHAIN_APPROX_SIMPLE); cv2.drawContours(overlay,contours,-1,(255,160,0),max(1,h//192)); cv2.rectangle(overlay,(l,t),(l+ns-1,t+ns-1),(0,220,255),max(1,h//192))
                crop=np.zeros((ns,ns,3),np.uint8); x0=max(0,l); y0=max(0,t); x1=min(h,l+ns); y1=min(h,t+ns)
                if x1>x0 and y1>y0: crop[y0-t:y1-t,x0-l:x1-l]=bgr[y0:y1,x0:x1]
                pad=1-max(0,x1-x0)*max(0,y1-y0)/(ns*ns)
                row.update(left=left,top=top,side=side,native_left=l,native_top=t,native_side=ns,padding_fraction=pad,status='review')
                cv2.imwrite(str(out/f'capture_{ident:03}_zoom.png'),crop)
            rows.append(row); print(f'Capture {ident}, grain {grain}: {row["status"]}',flush=True)
            def thumb(im): return cv2.resize(im,(320,320),interpolation=cv2.INTER_AREA if im.shape[0]>320 else cv2.INTER_LINEAR)
            panel=np.zeros((360,960,3),np.uint8); panel[40:]=np.hstack([thumb(bgr),thumb(overlay),thumb(crop) if crop is not None else np.zeros((320,320,3),np.uint8)])
            cv2.putText(panel,f'Capture {ident} | Grain {grain} | {row["status"]} | Original / Prediction + crop / Zoom natif',(6,25),cv2.FONT_HERSHEY_SIMPLEX,.6,(255,255,255),1,cv2.LINE_AA); panels.append(panel)
        orphans=sorted(n for v in index.values() for n in v if n not in seen)
    if rows:
        with (out/'results.csv').open('w',newline='',encoding='utf-8-sig') as f: wr=csv.DictWriter(f,fieldnames=list(rows[0])); wr.writeheader(); wr.writerows(rows)
    for i in range(0,len(panels),4): cv2.imwrite(str(out/f'planche_{i//4+1:03}.jpg'),np.vstack(panels[i:i+4]),[cv2.IMWRITE_JPEG_QUALITY,94])
    report=dict(backup=Path(a.backup).name,epoch=ck['epoch'],model_sha256=hashlib.sha256(Path(a.model).read_bytes()).hexdigest(),threshold=.025,factor=2,method='center_weighted',captures_db=len(captures),processed=len(rows),detected=sum(r['detected'] for r in rows),errors=errors,unlinked_crops=orphans,note='No ground truth: detected means nonempty prediction only, not verified success. Blue=prediction, yellow=crop. No green reference. Native zoom padded black outside image.')
    (out/'summary.json').write_text(json.dumps(report,indent=2),encoding='utf-8'); print(json.dumps(report,indent=2))
    with zipfile.ZipFile(out/'backup_partage.zip','w',zipfile.ZIP_DEFLATED) as z:
        for f in out.iterdir():
            if f.suffix in ('.csv','.json','.jpg','.png'): z.write(f,f.name)
if __name__=='__main__': main()
