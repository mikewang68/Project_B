import datetime as dt, os, secrets, json, threading, time, subprocess, socket
import http.server, http.cookiejar, urllib.request as net, urllib.error
from pathlib import Path

import csv,sys
folder=Path(sys.argv[1]).resolve()
settings=dict(x.split('=',1) for x in (folder/'private/connect.env').read_text().splitlines())
incoming=settings['WMS_PSMS_INBOUND_TOKEN']
root='http://127.0.0.1:18086'
client=net.build_opener(net.ProxyHandler({}),net.HTTPCookieProcessor(http.cookiejar.CookieJar()))
machine=net.build_opener(net.ProxyHandler({}))
base='/api/v1/integrations/psms'
ex=base+'/ex'
def req(path,data=None,status=200,headers=None):
    wire=path.startswith(base)
    h={'Content-Type':'application/json'}
    if wire:h['Authorization']='Bearer '+incoming
    elif data is not None:
        csrf=req('/api/v1/auth/csrf')
        h[csrf['headerName']]=csrf['token']
    h.update(headers or {})
    r=net.Request(root+path,None if data is None else json.dumps(data).encode(),h)
    try:res=(machine if wire else client).open(r,timeout=8)
    except urllib.error.HTTPError as e:res=e
    raw=res.read()
    body=json.loads(raw) if raw else {}
    assert res.status==status,(path,res.status,status,body.get('code'),body.get('message'))
    return body if wire or status>=400 else body.get('data')
assert machine.open(root+'/health/ready').status==200
req('/api/v1/auth/login',dict(company='LAB',username='operator',password=settings['OPPASS']))
task=sys.argv[2]
callback='--callback' in sys.argv
browser='--browser' in sys.argv
def ui(action):
    subprocess.run(['node',Path(__file__).with_name('operate.cjs'),folder,action,task],check=True)
path=base+'/inbound-tasks'
loc='01-03'
line=dict(lineId='01',goodCode='R16',plannedQty=12,unit='捆',batchCode=task)
order=dict(schemaVersion='1.0',eventId='SEND-'+task,taskId=task,version=1,planId='PL-'+task,workOrderId='WO-'+task,
           companyCode='LAB',ownerCode='LAB-A',expectedArrivalAt=dt.datetime.now(dt.timezone.utc).isoformat(timespec='seconds'),lines=[line])
reserve=dict(companyCode='LAB',ownerCode='LAB-A',warehouseCode='LAB-01',workOrderId=order['workOrderId'],
             planId=order['planId'],lineId='01',purpose='IN',goodCode='R16',batchCode=task,
             specification='HRB400E Φ16',unit='捆',quantity=12,stationCode='ST-01',weightKg=24120)
req(ex+'/candidates',dict(reserve,stationCode='ST-07'),422)
assert any(x['areaCode']=='SP-01' and x['locationCode']==loc and x['eligible'] for x in req(ex+'/candidates',reserve))
req(path,order,409)
req(path+'/'+task,status=404)
rid='ST-'+task
assert req(ex+'/reservations',dict(reservationId=rid,locationCode=loc,line=reserve))['state']=='HELD'
req(path,dict(order,lines=[dict(line,batchCode='MISMATCH')]),409)
assert req(path,order,202)==req(path,order,202)
req(path,dict(order,taskId='GY-other',eventId='OTHER-'+task),409)
uri='/api/v1/stockin/psms-tasks/'+task
who=next(x['id'] for x in req(uri+'/arrangement-options')['staff'] if x['username']=='operator')
def confirm(code,status):
    return req(uri+'/confirm',dict(warehouseCode='LAB-01',ownerCode='LAB-A',arrangement=dict(leaderId=who,memberIds=[],locations=[dict(lineId='01',locationCode=code)])),status)
def assignment(action):
    assert folder.name.startswith('WmsServer01-')
    env=dict(os.environ,PGPASSWORD=(folder/'private/db.keys').read_text().splitlines()[0])
    subprocess.run(['java','-cp','.;lib/*','Tools',action],env=env,cwd=folder,check=True,stdout=subprocess.DEVNULL)
confirm('01-02',409)
assignment('block')
confirm(loc,409)
assignment('free')
if browser:ui('confirm')
info=confirm(loc,200)
assert req(ex+'/reservations/'+rid+'/recheck',{})['state']=='BOUND'
print('PASS strict hold / batch / replay / second task / wrong location / binding')
detail='/api/v1/stockin/'+str(info['wmsOrderId'])
lid=req(detail)['lines'][0]['id']
assert req(detail+'/bundle-mode') is True
import io
ops=[]
def export():
    with client.open(root+detail+'/bundles.csv') as r:
        assert 'no-store' in r.headers['Cache-Control']
        raw=r.read()
        result=list(csv.DictReader(io.StringIO(raw.decode('utf-8-sig'))))
        if len(result) in (5,12):
            key='callback' if callback else 'off'
            (Path('.run')/f'stage2-{key}-{len(result)}.csv').write_bytes(raw)
        return result
def reconcile(end):
    for _ in range(100):
        a=req(detail+'/reconciliation')
        if not callback or a['delivered']==a['events']:break
        time.sleep(.2)
    print('RECONCILE',a,flush=True)
    assert a['matched'] and a['received']==a['labels']==end and a['writable']
    assert a['events']=={0:1,5:2,12:3}[end] and not a['blocked']
    assert a['callbackEnabled']==callback and a['complete']==(callback and end==12)
    assert a['delivered']==(a['events'] if callback else 0)
    assert a['attempts']==(a['events']+int(end>=5) if callback else 0)
    assert a['weightKg']==sum(1997+2*i for i in range(1,end+1))
assert export()==[]
reconcile(0)
for seq,start,end in [(2,1,5),(3,6,12)]:
    weights=[dict(label=task+'-'+str(i),kg=1997+2*i,evidence='TEST-'+str(i)) for i in range(start,end+1)]
    row=dict(lineId=lid,quantity=len(weights),locationCode=loc,serialCodes=[v['label'] for v in weights])
    def receive(values,status=200):
        body=dict(idempotencyKey=task+'-R'+str(seq),allowOverReceipt=False,lines=[dict(row,bundleWeights=values)])
        return req(detail+'/receipts',body,status)
    assignment('block')
    receive(weights,409)
    assignment('free')
    receive([],409)
    receive([dict(weights[0],kg=0)]+weights[1:],409)
    receive([dict(weights[0],label='MISMATCH')]+weights[1:],409)
    if seq==3:
        receive([dict(weights[0],kg=2000)]+weights[1:],409)
        saved=row['serialCodes'][0]
        row['serialCodes'][0]=task+'-1'
        receive([dict(weights[0],label=task+'-1')]+weights[1:],400)
        row['serialCodes'][0]=saved
        assert len(export())==5
    assert req(path+'/'+task)['lastSequence']==seq-1
    if browser:
        ui(str(end))
        sent=json.loads((folder/'browser-body.json').read_text())
        op=req(detail+'/receipts',sent)['operationCode']
        sent['lines'][0]['bundleWeights'][0]['kg']=1
        req(detail+'/receipts',sent,409)
    else:
        op=receive(weights)['operationCode']
        assert op==receive(weights)['operationCode']
        receive([dict(weights[0],kg=1)]+weights[1:],409)
    reconcile(end)
    ops.append(op)
    rows=export()
    assert len(rows)==end and len({r['唯一标签'] for r in rows})==end
    assert all(r['预留号']==rid and r['实际货位']==loc and r['仓储单号']==info['wmsOrderCode'] and r['投递尝试次数']==(('2' if r['事件序号']=='2' else '1') if callback else '0') and r['投递状态']==('DELIVERED' if callback else 'PENDING') for r in rows)
    assert all(r['收货操作号']==op and r['事件序号']==str(seq) for r in rows[start-1:])
    assert len({r['收货事件号'] for r in rows})==seq-1
    for r in rows:
        i=int(r['唯一标签'].split('-')[-1])
        assert float(r['逐捆实重kg'])==1997+2*i and r['称重凭据']=='TEST-'+str(i)
    if end==5 and os.getenv('NODE_LIB'):
        subprocess.run(['node',Path(__file__).with_name('screen.cjs'),folder],check=True)
    print('PASS rollback / idempotency / export',end)
assert len(set(ops))==2 and sum(float(r['逐捆实重kg']) for r in rows)==24120
assert all(r['任务状态']=='FULLY_RECEIVED' and float(r['未收捆数'])==0 for r in rows)
print('PASS 24120 kg, 2 operations, 12 labels')
if callback:
    import sqlite3
    with sqlite3.connect(folder/'private-receiver.sqlite') as db:
        seen=db.execute('SELECT body,attempts FROM inbox ORDER BY seq').fetchall()
    assert [n for _,n in seen]==[1,2,1]
    for i,(body,_) in enumerate(seen):
        e=json.loads(body)
        assert e['eventType']==['WAREHOUSE_CONFIRMED','PARTIALLY_RECEIVED','FULLY_RECEIVED'][i]
        assert e['wmsOrderCode']==info['wmsOrderCode'] and e['sequence']==i+1
        if i==0:
            assert e['receiptOperationCode'] is None and e['lines']==[]
        else:
            assert e['lines']==[dict(lineId='01',goodCode='R16',unit='捆',receivedDelta=[0,5,7][i],receivedQty=[0,5,12][i],remainingQty=[12,7,0][i])]
            assert e['receiptOperationCode']==ops[i-1]
            assert sum(r['收货事件号']==e['eventId'] for r in rows)==[0,5,7][i]
    print('PASS mock PSMS 3 committed events / 4 attempts / same-event retry after 503')
else:
    print('PASS callback off, no attempts')
assignment('drift')
bad=req(detail+'/reconciliation')
assert not bad['matched'] and not bad['complete']
assignment('restore')
assert req(detail+'/reconciliation')['matched']
print('PASS +1 kg mismatch detected, fixture restored')
