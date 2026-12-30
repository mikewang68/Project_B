"""Run only on a clean loopback fixture. No production credentials or connections."""
import tempfile, shutil, subprocess as sp, sys, socket, os
from pathlib import Path
here=Path(__file__).resolve().parent
app=here.parents[2]
base=app/'.run/psms29/WMS01'
for port in (15486,18086):
    with socket.socket() as sock:
        sock.bind(('127.0.0.1',port))
with tempfile.TemporaryDirectory(prefix='WmsServer01-') as tmp:
    work=Path(tmp)
    shutil.copytree(base,work,dirs_exist_ok=True,ignore=shutil.ignore_patterns('classes','private','sql'))
    shutil.copytree(app/'target/classes',work/'classes')
    shutil.copytree(app/'.run/steel01-static',work/'classes/static',dirs_exist_ok=True)
    sql=work/'sql'
    sql.mkdir()
    (sql/'00-000.sql').write_text("""CREATE SCHEMA wms;
CREATE ROLE bpoc_wms_runtime;
GRANT bpoc_wms_runtime TO wms_app;
ALTER DATABASE mt_wms SET search_path=wms;
SET search_path=wms;
""")
    for f in (base/'sql').glob('*.sql'):
        if not f.name.startswith(('24-','25-','34-')):
            (sql/f.name).write_bytes(f.read_text(encoding='utf8').replace('public','wms').encode())
    (sql/'34-schema.sql').write_text("""UPDATE wms_work_area SET code='REBAR-BAY-01' WHERE code='SP-01';
ALTER TABLE wms_location RENAME COLUMN lab_locked TO fixture_locked;
ALTER TABLE wms_location RENAME COLUMN lab_material TO fixture_material;
ALTER TABLE wms_work_area RENAME COLUMN lab_isolated TO fixture_isolated;
CREATE TABLE wms_location_material_rule(location_id bigint,good_id bigint,enabled boolean);
CREATE TABLE wms_location_assignment(location_id bigint,state varchar(16),released_at timestamptz);
ALTER DEFAULT PRIVILEGES FOR USER omm IN SCHEMA wms REVOKE ALL ON TABLES FROM wms_app;
""")
    baseline=(app.parents[1]/'数据库结构评审_20261130/整合库_v1.0_最终确定版/sql/20_wms.sql').read_text(encoding='utf8')
    label_sql=baseline[baseline.index('ALTER TABLE inv_serial',baseline.index('-- 单捆标签、历史位置')):baseline.index('ALTER TABLE wms_device_receipt ADD COLUMN receipt_id')]
    (sql/'34-trace.sql').write_bytes(("CREATE TABLE wms_workflow_event(id bigint primary key); CREATE TABLE wms_measurement_record(id bigint primary key);"+label_sql+"""
GRANT SELECT,INSERT ON inv_serial_label,inv_serial_movement TO bpoc_wms_runtime;
GRANT USAGE,SELECT ON SEQUENCE inv_serial_label_id_seq,inv_serial_movement_id_seq TO bpoc_wms_runtime;
""").encode())
    shutil.copyfile(here/'01-wms-psms.sql',sql/'35-increment.sql')
    tool=work/'Tools.java'
    source=tool.read_text(encoding='utf8').replace('SP-01','REBAR-BAY-01')
    tool.write_bytes(source.replace('   if(args[0].equals("install")){\n    c.setAutoCommit','''   if(args[0].equals("block"))s.execute("INSERT INTO wms_location_assignment(location_id,state) SELECT id,'IN_PROGRESS' FROM wms_location WHERE code='01-03'");
   if(args[0].equals("free"))s.execute("UPDATE wms_location_assignment SET state='RELEASED',released_at=now() WHERE state='IN_PROGRESS'");
   if(args[0].equals("drift"))s.execute("UPDATE inv_serial SET weight_kg=weight_kg+1 WHERE id=(SELECT min(id) FROM inv_serial)");
   if(args[0].equals("restore"))s.execute("UPDATE inv_serial SET weight_kg=(SELECT b.weight_kg FROM psms01_bundle b WHERE b.serial_id=inv_serial.id) WHERE id=(SELECT min(id) FROM inv_serial)");
   if(args[0].equals("verify")){
       if(!value(s,"SELECT count(*) FROM inv_balance WHERE available_qty=12 AND allocated_qty=0 AND frozen_qty=0").equals("1"))throw new Exception("Balance mismatch");
       if(!value(s,"SELECT count(*) FROM stockin_receipt").equals("2"))throw new Exception("Receipt count mismatch");
       if(!value(s,"SELECT count(*) FROM inv_serial_label l JOIN inv_serial_movement m ON m.serial_id=l.serial_id JOIN psms01_bundle b ON b.serial_id=m.serial_id AND b.receipt_id=m.stockin_receipt_id JOIN inv_operation o ON o.id=m.operation_id JOIN stockin_receipt r ON r.id=b.receipt_id AND r.operation_code=o.operation_code WHERE l.label_type='BARCODE' AND m.movement_kind='RECEIVE' AND m.to_location_id=r.location_id").equals("12"))throw new Exception("Trace mismatch");
       if(!value(s,"SELECT count(*) FROM wms_psms_outbox WHERE attempts=0 AND state='PENDING'").equals("3"))throw new Exception("Outbox mismatch");
    }
    if(args[0].equals("install")){
    c.setAutoCommit''').encode())
    if '--callback' in sys.argv:
        tool.write_bytes(tool.read_bytes().replace(b"attempts=0 AND state='PENDING'",b"attempts>0 AND state='DELIVERED'"))
    assert b'Trace mismatch' in tool.read_bytes()
    sp.run(['javac','-encoding','UTF-8','-cp','.;lib/*','Tools.java'],cwd=work,check=True)
    import secrets
    task='GY-'+secrets.token_hex(6)
    callback='--callback' in sys.argv
    if '--browser' in sys.argv and not callback:raise ValueError('Use --browser with --callback')
    mock=None
    ps=work/'run.ps1'
    script=ps.read_text(encoding='utf-8-sig').replace('currentSchema=public','currentSchema=wms').replace('-Dwms.portable.bundles=true','-DWMS_PSMS_STEEL01_ENABLED=true')
    script=script.replace("$env:WMS_PSMS_ENABLED='true'", "$env:WMS_PSMS_ENABLED='true'\n$env:WMS_PSMS_STEEL01_WRITE_ENABLED='true'")
    script=script.replace("='dev,panel'", "='dev'").replace('Callback OFF.', 'Verify callback state via reconciliation.')
    if callback:
        import mock_process
        mock=mock_process.start(work,task)
        script=script.replace("$env:WMS_PSMS_CALLBACK_ENABLED='false'",
            f"$env:WMS_PSMS_CALLBACK_ENABLED='true'\n$env:WMS_PSMS_STEEL01_CALLBACK_TASK='{task}'\n$env:WMS_PSMS_POLL_MS='300'\n$env:WMS_PSMS_INITIAL_MS='500'")
        script=script.replace('127.0.0.1:20910/',f'127.0.0.1:{mock.server_port}/')
        assert f'127.0.0.1:{mock.server_port}/api/integrations/wms/inbound-events' in script
    ps.write_text('\n'.join(line for line in script.splitlines() if 'Wrong instance' not in line),encoding='utf-8-sig')
    def run(mode):
        with (work/'runner.log').open('ab') as log:
            sp.run(['powershell.exe','-NoProfile','-ExecutionPolicy','Bypass','-File','run.ps1',mode],cwd=work,
                   stdin=sp.DEVNULL,stdout=log,stderr=sp.STDOUT,check=True)
    try:
        run('start')
        sp.run([sys.executable,here/'verify.py',work,task,*sys.argv[1:]],check=True)
        env=dict(os.environ,PGPASSWORD=(work/'private/db.keys').read_text().splitlines()[0])
        sp.run(['java','-cp','.;lib/*','Tools','verify'],env=env,cwd=work,check=True)
        print('PASS unified label, movement and outbox checks')
    except Exception:
        for file in [work/'runner.log',work/'private/wms.log',work/'private/wms.err']:
            if file.exists(): shutil.copyfile(file,app/'.run'/('r01-'+file.name))
        raise
    finally:
        if mock:
            mock.shutdown()
            mock.server_close()
        if (work/'private/db.keys').exists():run('stop')
