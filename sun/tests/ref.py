import ephem, random, json, math, datetime
random.seed(1)
out=[]
locs=[(32.78,-96.8),(60,25),(-45,170),(0,0),(78,15),(-70,-60),(1.29,103.85)]
for k in range(4000):
    lat,lon=locs[k%len(locs)]
    yr = random.choice([1700,1800,1900,1950,2000,2026,2050,2100,2200,2400])
    dt=datetime.datetime(yr,1,1)+datetime.timedelta(days=random.random()*365)
    o=ephem.Observer(); o.lat=str(lat); o.lon=str(lon); o.elevation=0; o.pressure=0; o.date=ephem.Date(dt)
    s=ephem.Sun(o)
    ms=(dt-datetime.datetime(1970,1,1)).total_seconds()*1000
    out.append([ms,lat,lon,math.degrees(s.alt),math.degrees(s.az),yr])
json.dump(out,open('test/ref.json','w'))
# sunrise refs: ephem with horizon -0:50 (≈ -0.833), pressure 0, sunrise of upper limb handled by horizon incl. radius => use_center=True
o=ephem.Observer(); o.pressure=0; o.horizon='-0:49.98'
r=[]
for name,lat,lon,d in [('Dallas',32.78,-96.8,'2026/6/21'),('Dallas',32.78,-96.8,'2026/1/15'),('Tokyo',35.68,139.69,'2026/6/20'),('Reykjavik',64.15,-21.94,'2026/3/20')]:
    o.lat=str(lat);o.lon=str(lon);o.date=d
    rs=o.next_rising(ephem.Sun(),use_center=True)
    r.append([name,lat,lon,str(ephem.Date(rs))])
print(json.dumps(r))
