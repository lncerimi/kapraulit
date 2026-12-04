import sys, time
from timezonefinder import TimezoneFinder
tf=TimezoneFinder(in_memory=True)
step=float(sys.argv[1])
nlat=int(180/step); nlon=int(360/step)
names=[]; idx={}
rows=[]
t=time.time()
for i in range(nlat):
    lat=90-step*(i+0.5)
    row=[]
    for j in range(nlon):
        lon=-180+step*(j+0.5)
        z=tf.timezone_at(lng=lon,lat=lat) or ''
        if z.startswith('Etc/') or z=='' : k=-1
        else:
            if z not in idx: idx[z]=len(names); names.append(z)
            k=idx[z]
        row.append(k)
    rows.append(row)
# RLE: per row, runs "k*len" ; encode k as base36 (ocean='~'), len base36
def b36(n):
    s='0123456789abcdefghijklmnopqrstuvwxyz'; o=''
    while True:
        o=s[n%36]+o; n//=36
        if n==0: return o
enc=[]
for row in rows:
    runs=[]; prev=row[0]; c=1
    for k in row[1:]:
        if k==prev: c+=1
        else: runs.append((prev,c)); prev=k; c=1
    runs.append((prev,c))
    enc.append(','.join(('~' if k<0 else b36(k))+('' if n==1 else '.'+b36(n)) for k,n in runs))
data='|'.join(enc)
open(f'grid_{step}.txt','w').write(';'.join(names)+'#'+data)
print(step, len(names), len(data), round(time.time()-t,1),'s')
