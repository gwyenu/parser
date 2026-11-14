#!/usr/bin/env python3
"""Explicit, independent append-only state backfill; never touches production facts."""
import argparse,bz2,csv,hashlib,json,os,re,subprocess,tempfile
from pathlib import Path
import pymysql
p=argparse.ArgumentParser();p.add_argument('platform',type=Path);p.add_argument('output',type=Path);p.add_argument('--matches',nargs='+',type=int,required=True);a=p.parse_args()
r=a.platform.resolve();out=a.output.resolve();out.mkdir(parents=True,exist_ok=True)
env={}
for line in (r/'.env').read_text().splitlines():
 if '=' in line and not line.lstrip().startswith('#'):
  k,v=line.split('=',1);env[k.strip()]=v.strip().strip('\"\'')
c=pymysql.connect(host='127.0.0.1',port=int(env.get('MYSQL_PORT',3306)),user='root',password=env['MYSQL_ROOT_PASSWORD'],database=env.get('MYSQL_DATABASE','dota2_meme'),cursorclass=pymysql.cursors.DictCursor)
q=c.cursor()
q.execute('''CREATE TABLE IF NOT EXISTS t_match_unit_state_change (
 id BIGINT PRIMARY KEY AUTO_INCREMENT, match_id BIGINT NOT NULL, hero_slot INT NOT NULL,
 bit INT NOT NULL, state_name VARCHAR(96) NOT NULL, start_s DECIMAL(14,6) NOT NULL,
 end_s DECIMAL(14,6) NOT NULL, start_missing BOOLEAN NOT NULL, end_missing BOOLEAN NOT NULL,
 entity_handle BIGINT NOT NULL, parse_run_id VARCHAR(96) NOT NULL,
 replay_sha256 CHAR(64) NOT NULL, enum_sha256 CHAR(64) NOT NULL,
 UNIQUE KEY state_interval(match_id,hero_slot,bit,start_s), KEY state_window(match_id,hero_slot,start_s,end_s)
) ENGINE=InnoDB''')
enum=out/'state-enum.tsv';subprocess.run(['python3',str(r/'parser/src/main/java/opendota/spike/generate_enum.py'),str(r/'parser/src/main/java/opendota/spike/sources/modifierstate-6932.h'),str(enum)],check=True)
ehash=hashlib.sha256(enum.read_bytes()).hexdigest();java=Path(os.environ.get('UNIT_STATE_JAVA_HOME',str(Path.home()/'.sdkman/candidates/java/21.0.11-homebrew')))/'bin/java'
results=[]
for mid in a.matches:
 q.execute("SELECT parse_run_id FROM t_match WHERE match_id=%s AND status='DONE' AND facts_status='VERIFIED' AND life_event_status='VERIFIED'",(mid,));row=q.fetchone()
 if not row:raise RuntimeError(f'{mid}: incomplete parsed match')
 replay=r/'runtime/data/replays'/f'{mid}.dem';packed=Path(str(replay)+'.bz2')
 if not replay.exists() and not packed.exists():results.append(dict(matchId=mid,status='missing replay'));continue
 dest=out/str(mid)
 if dest.exists():raise RuntimeError(f'Output already exists: {dest}; choose a fresh directory')
 with tempfile.TemporaryDirectory(prefix='unit-state-') as tmp:
  if not replay.exists():
   replay=Path(tmp)/f'{mid}.dem'
   import shutil
   with packed.open('rb') as raw:magic=raw.read(4)
   if magic==b'\x28\xb5\x2f\xfd':  # Valve now serves zstd under the .bz2 name (same check as ReplayDownloadService)
    import zstandard
    with packed.open('rb') as src,replay.open('wb') as dst:zstandard.ZstdDecompressor().copy_stream(src,dst)
   else:
    with bz2.open(packed,'rb') as src,replay.open('wb') as dst:shutil.copyfileobj(src,dst)
  hasher=hashlib.sha256()
  with replay.open('rb') as source:
   for chunk in iter(lambda:source.read(1024*1024),b''):hasher.update(chunk)
  digest=hasher.hexdigest()
  q.execute('SELECT COUNT(*) n FROM t_match_unit_state_change WHERE match_id=%s',(mid,))
  if q.fetchone()['n']:raise RuntimeError(f'{mid}: existing state rows; refusing overwrite')
  subprocess.run([str(java),'-Xmx2g','-cp',str(r/'parser/target/classes')+':'+str(r/'parser/target/stats-0.2.0.jar'),'opendota.spike.UnitStateBackfill',str(replay),str(dest),str(enum)],check=True)
  info=(dest/'file-info.txt').read_text();match=re.search(r'match_id: (\d+)',info)
  if not match or int(match[1])!=mid:raise RuntimeError('Replay match identity mismatch')
  q.execute('SELECT slot,hero_id FROM t_match_player WHERE match_id=%s',(mid,))
  expected={x['slot']:x['hero_id'] for x in q.fetchall()}
  actual={int(x['hero_slot']):int(x['hero_id']) for x in csv.DictReader((dest/'roster.csv').open())}
  if actual!=expected:raise RuntimeError('Selected replay heroes disagree with stored roster')
  rows=list(csv.DictReader((dest/'intervals.csv').open()))
  if {int(x['hero_slot']) for x in rows}!=set(range(10)):raise RuntimeError('Incomplete state slots')
  values=[(mid,int(x['hero_slot']),int(x['bit']),x['state_name'],x['start_s'],x['end_s'],x['start_missing']=='true',x['end_missing']=='true',int(x['entity_handle']),row['parse_run_id'],digest,ehash) for x in rows]
  try:
   q.executemany('INSERT INTO t_match_unit_state_change (match_id,hero_slot,bit,state_name,start_s,end_s,start_missing,end_missing,entity_handle,parse_run_id,replay_sha256,enum_sha256) VALUES ('+','.join(['%s']*12)+')',values);c.commit()
  except Exception:c.rollback();raise
  stats=json.loads((dest/'summary.json').read_text());results.append(dict(matchId=mid,status='inserted',replaySha256=digest,enumSha256=ehash,**stats));print(mid,stats,flush=True)
 (out/'backfill-statistics.json').write_text(json.dumps(results,indent=2))
c.close()
