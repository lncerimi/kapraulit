const fs=require('fs'), vm=require('vm');
const html=fs.readFileSync(process.argv[2],'utf8');
const core=/<script id="solar-core">([\s\S]*?)<\/script>/.exec(html)[1];
const ctx={Intl,Math,Date,console}; ctx.globalThis=ctx; vm.createContext(ctx); vm.runInContext(core,ctx);
const S=ctx.SolarCore;
const REF=JSON.parse(fs.readFileSync(process.argv[3]));
function zoneFor(lat,lon){const g=S.guessZone(lat,lon);return {z:S.makeZone(g.spec),g};}
function day(lat,lon,y,m,d,tz){const z=tz?S.makeZone(tz):zoneFor(lat,lon).z;return S.computeDay(lat,lon,z,y,m,d);}
function ev(D,key){return D.events.find(e=>e.key===key);}
function hm(D,ms){const w=S.wallParts(ms,D.offAt(ms));return `${String(w.h).padStart(2,'0')}:${String(w.mi).padStart(2,'0')}`;}
let fails=0; function check(name,ok,info){console.log((ok?'PASS':'FAIL')+'  '+name+'  '+info); if(!ok)fails++;}

console.log('--- 1. Equinox azimuth (March 20 2026 equinox 14:46 UTC) ---');
for (const [n,lat,lon] of [['Equator 0,0',0,0],['Dallas',32.78,-96.8],['Sydney',-33.87,151.21],['Oslo',59.91,10.75],['Quito',-0.18,-78.47]]) {
  const D=day(lat,lon,2026,3,20), r=ev(D,'SUNRISE_R'), s=ev(D,'SUNRISE_S');
  const ar=S.sunPosition(r.ms,lat,lon).azimuth, as=S.sunPosition(s.ms,lat,lon).azimuth;
  // allowed error grows with latitude because the sun moves obliquely and is at -0.833 deg; also day is ~0.5d off exact equinox
  const tol = 1 + Math.abs(Math.tan(lat*Math.PI/180))*0.9;
  check(`${n}: sunrise az`, Math.abs(ar-90)<tol, `${ar.toFixed(2)}° (tol ±${tol.toFixed(2)}), sunset az ${as.toFixed(2)}°`);
  check(`${n}: sunset az`, Math.abs(as-270)<tol, `${as.toFixed(2)}°`);
}
console.log('--- 2. N-hemisphere solar noon azimuth = 180 ---');
for (const [n,lat,lon,mo] of [['Dallas Jun',32.78,-96.8,6],['Dallas Dec',32.78,-96.8,12],['London Mar',51.5,-0.12,3],['Tokyo Sep',35.68,139.69,9],['Reykjavik Jun',64.15,-21.94,6]]) {
  const D=day(lat,lon,2026,mo,15);
  check(`${n}`, Math.abs(D.noon.azimuth-180)<0.01, `az ${D.noon.azimuth.toFixed(4)}° at ${hm(D,D.noon.ms)} ${D.zone.name}`);
}
console.log('--- 3. Solstice noon altitude ---');
{ const lat=32.78, D=day(lat,-96.8,2026,6,21); const exp=90-lat+23.44;
  check('Dallas Jun 21 noon alt', Math.abs(D.noon.altitude-exp)<0.05, `${D.noon.altitude.toFixed(3)}° vs expected ${exp.toFixed(3)}°`);
  const D2=day(lat,-96.8,2026,12,21); const exp2=90-lat-23.44;
  check('Dallas Dec 21 noon alt', Math.abs(D2.noon.altitude-exp2)<0.05, `${D2.noon.altitude.toFixed(3)}° vs expected ${exp2.toFixed(3)}°`);
}
console.log('--- 4. Arctic summer solstice / polar night ---');
for (const [n,lat,lon] of [['Tromsø',69.65,18.96],['Longyearbyen',78.22,15.65],['North Pole',90,0]]) {
  const D=day(lat,lon,2026,6,21); const m=D.missing.filter(x=>x.key.startsWith('SUNRISE'));
  check(`${n} Jun 21: no sunset`, !ev(D,'SUNRISE_S') && !ev(D,'SUNRISE_R') && m.length===2 && /never sets/.test(m[0].why), `"${m[0]&&m[0].why}", min alt ${D.minAlt.toFixed(2)}°, events: ${D.events.map(e=>e.key).join(',')}`);
  const W=day(lat,lon,2026,12,21); const mw=W.missing.filter(x=>x.key.startsWith('SUNRISE'));
  check(`${n} Dec 21: no sunrise`, mw.length===2 && /never rises/.test(mw[0].why), `"${mw[0]&&mw[0].why}", max alt ${W.maxAlt.toFixed(2)}°`);
}
console.log('--- 5. Golden hour duration: tropical vs far north (Jun 21 2026 and Mar 20) ---');
for (const [mo,d] of [[6,21],[3,20],[12,21]]) {
  const a=day(1.29,103.85,2026,mo,d), b=day(64.15,-21.94,2026,mo,d), c=day(60.17,24.94,2026,mo,d);
  check(`${mo}/${d} Singapore < Reykjavik`, b.stats.goldenMin > 1.5*a.stats.goldenMin || b.stats.goldenMin===0,
    `Singapore ${a.stats.goldenMin} min, Helsinki ${c.stats.goldenMin} min, Reykjavik ${b.stats.goldenMin} min (sum of morning+evening)`);
}
console.log('--- 6. Timezone correctness (browser/process TZ = '+Intl.DateTimeFormat().resolvedOptions().timeZone+') ---');
{ // Tokyo: sunrise Jun 21 ~04:25 JST; Sydney Jun 21 ~07:00 AEST; Los Angeles Jul 4 ~05:47 PDT; Dallas Jan 15 ~07:30 CST
  // references: PyEphem sunrise UTC converted by hand to local (Tokyo 19:25:39Z+9, Dallas 13:29:40Z−6 CST, 11:19:40Z−5 CDT)
  for (const [n,lat,lon,y,mo,d,expZone,exp] of [['Tokyo',35.68,139.69,2026,6,21,'Asia/Tokyo','04:25'],['Dallas winter',32.78,-96.8,2026,1,15,'America/Chicago','07:29'],
       ['Dallas summer (DST)',32.78,-96.8,2026,6,21,'America/Chicago','06:19'],['Sydney',-33.87,151.21,2026,6,21,'Australia/Sydney','06:59'],['Kathmandu (UTC+5:45)',27.7,85.32,2026,6,21,'Asia/Kathmandu','05:08']]) {
    const {z,g}=zoneFor(lat,lon); const D=S.computeDay(lat,lon,z,y,mo,d); const r=ev(D,'SUNRISE_R');
    const got=hm(D,r.ms); const [eh,em]=exp.split(':').map(Number); const [gh,gm]=got.split(':').map(Number);
    check(`${n} sunrise ${y}-${mo}-${d}`, z.name===expZone && Math.abs((gh*60+gm)-(eh*60+em))<=2, `${got} ${z.name} (UTC${S.fmtOffset(D.offAt(r.ms))}) — reference ≈${exp}; UTC instant ${new Date(r.ms).toISOString()}`);
  }
}
console.log('--- Cross-check vs PyEphem 4.2.1 (VSOP87; independent), 1700-2400, 4000 samples ---');
{ let maxAlt=0,maxAz=0; for (const [ms,lat,lon,alt,az] of REF) { const a=S.sunPosition(ms,lat,lon);
    maxAlt=Math.max(maxAlt,Math.abs(a.altitude-alt)); if (alt>0&&alt<70&&Math.abs(lat)<75) maxAz=Math.max(maxAz,Math.abs(S.angDiff(a.azimuth,az))); }
  check('position vs PyEphem', maxAlt<0.05 && maxAz<0.05, `max |Δalt| ${maxAlt.toFixed(4)}°, max |Δaz| ${maxAz.toFixed(4)}°`);
  for (const [n,lat,lon,iso,y,m,d] of [['Dallas',32.78,-96.8,'2026-06-21T11:19:40Z',2026,6,21],['Dallas',32.78,-96.8,'2026-01-15T13:29:40Z',2026,1,15],['Tokyo',35.68,139.69,'2026-06-20T19:25:39Z',2026,6,21],['Reykjavik',64.15,-21.94,'2026-03-20T07:28:37Z',2026,3,20]]) {
    const D=day(lat,lon,y,m,d), r=ev(D,'SUNRISE_R'); const dt=(r.ms-Date.parse(iso))/1000;
    check(`${n} ${y}-${m}-${d} sunrise vs PyEphem`, Math.abs(dt)<5, `Δ ${dt.toFixed(1)} s`);
  }
}
console.log('--- Offline zone lookup ---');
{ for (const [n,lat,lon,exp] of [['Dallas',32.78,-96.8,'America/Chicago'],['El Paso',31.76,-106.49,'America/Denver'],['Phoenix',33.45,-112.07,'America/Phoenix'],
    ['Indianapolis',39.77,-86.16,'America/Indiana/Indianapolis'],['Mumbai',19.08,72.88,'Asia/Kolkata'],['Lhasa',29.65,91.17,'Asia/Shanghai'],['Adelaide',-34.93,138.6,'Australia/Adelaide'],
    ['Broken Hill',-31.95,141.45,'Australia/Broken_Hill'],['St. John\'s',47.56,-52.71,'America/St_Johns'],['Tijuana',32.51,-117.04,'America/Los_Angeles'],['Tromsø',69.65,18.96,'Europe/Oslo'],
    ['Honolulu',21.31,-157.86,'Pacific/Honolulu'],['Chatham Is.',-43.95,-176.56,'Pacific/Chatham'],['Madrid',40.42,-3.70,'Europe/Madrid'],['Yosemite Valley',37.74,-119.59,'America/Los_Angeles']]) {
    const g=S.guessZone(lat,lon), z=S.makeZone(g.spec); check(`zone ${n}`, z.name===exp, `${z.name} via ${g.method}`); }
}
console.log('--- Edge cases ---');
{ const D=day(40.71,-74.0,2026,3,8); check('NYC DST start day length', D.minutes===1380, `${D.minutes} min; sunrise ${hm(D,ev(D,'SUNRISE_R').ms)} ${D.zone.abbr(ev(D,'SUNRISE_R').ms)}`);
  const D2=day(40.71,-74.0,2026,11,1); check('NYC DST end day length', D2.minutes===1500, `${D2.minutes} min; sunrise ${hm(D2,ev(D2,'SUNRISE_R').ms)} ${D2.zone.abbr(ev(D2,'SUNRISE_R').ms)}, sunset ${hm(D2,ev(D2,'SUNRISE_S').ms)}`);
  const L=day(51.5,-0.12,2026,6,21); const m=L.missing.filter(x=>x.key.startsWith('ASTRO'));
  check('London Jun 21: no astronomical night', m.length===2, `"${m[0]&&m[0].why}"`);
  for (const lon of [180,-180,179.99,-179.99,540,-200]) { const D=day(-17.7,lon,2026,6,1); check(`Fiji-ish lon ${lon}`, !!ev(D,'SUNRISE_R') && isFinite(D.noon.altitude), `zone ${D.zone.name}, sunrise ${hm(D,ev(D,'SUNRISE_R').ms)}, normLon ${S.normLon(lon)}`); }
  for (const [lat,lon] of [[0,0],[90,0],[-90,0],[90,123],[-90,-45]]) { for (const mo of [3,6,9,12]) { const D=day(lat,lon,2026,mo,20); const bad=D.events.some(e=>!isFinite(e.ms))||!D.alt.every(isFinite); if(bad) check(`lat ${lat} lon ${lon} m${mo}`,false,'non-finite'); } }
  check('Equator & poles all months', true, 'no non-finite values');
  const P=day(-90,0,2026,12,21); check('South Pole Dec 21 altitude ≈ 23.44 constant', Math.abs(P.maxAlt-23.44)<0.05 && P.maxAlt-P.minAlt<0.05, `range ${P.minAlt.toFixed(3)}..${P.maxAlt.toFixed(3)}`);
  const pole=S.guessZone(90,0); check('North pole zone guess', true, `${pole.method} ${S.makeZone(pole.spec).name}`);
  const sval=S.guessZone(78.22,15.65); check('Svalbard zone', S.makeZone(sval.spec).name==='Arctic/Longyearbyen', S.makeZone(sval.spec).name+' via '+sval.method);
  const ocean=S.guessZone(-40,-130); check('South Pacific zone guess nautical', ocean.method==='nautical', `${S.makeZone(ocean.spec).name}`);
  // far dates
  for (const y of [1066,1700,2400,2999]) { const D=day(32.78,-96.8,y,6,21); const exp=90-32.78+23.44; check(`year ${y} solstice noon alt`, Math.abs(D.noon.altitude-exp)<0.35, `${D.noon.altitude.toFixed(3)}° (obliquity drifts slowly: ~23.44° today), sunrise ${hm(D,ev(D,'SUNRISE_R').ms)} UTC${S.fmtOffset(D.offAt(D.start))}`); }
}
console.log(fails? `\n${fails} FAILURES`:'\nALL PASS');
