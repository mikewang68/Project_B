#!/usr/bin/env python3
"""Exercise the local SCS workbench, alert ledger, and H5 through a simulated station."""

import argparse
import csv
from datetime import datetime, timedelta, timezone
import hashlib
import json
from pathlib import Path
from time import monotonic
from urllib.parse import quote, urlencode
from urllib.request import Request, urlopen
from uuid import uuid4

from playwright.sync_api import expect, sync_playwright


def save(root, name, data):
    (root / (name + '.json')).write_text(json.dumps(data, ensure_ascii=False, indent=2), encoding='utf-8')


def seed(mock, operation, body=None):
    req = Request(mock + '/' + operation, data=json.dumps(body or {}).encode(),
                  headers={'Content-Type': 'application/json'}, method='POST')
    with urlopen(req, timeout=40) as response:
        return json.load(response)


def login(browser, web, role, path, mobile=False):
    context = browser.new_context(base_url=web, accept_downloads=True, timezone_id='Asia/Taipei',
                                  viewport={'width': 390 if mobile else 1440, 'height': 844 if mobile else 1000},
                                  is_mobile=mobile, has_touch=mobile)
    page = context.new_page()
    page.goto(web + '/__accept/login/' + role + '?next=' + quote(path, safe=''), timeout=60000,
              wait_until='domcontentloaded')
    return page


def call(page, method, path, status=200, body=None, multipart=None):
    trace = 'scs-1517-' + uuid4().hex[:12]
    headers = {'X-Trace-Id': trace}
    if method != 'GET':
        me = page.request.get('/api/v1/auth/me')
        assert me.ok and me.json()['csrfToken']
        headers.update({'X-SCS-CSRF': me.json()['csrfToken'], 'Idempotency-Key': uuid4().hex})
    response = page.request.fetch('/api/v1' + path, method=method, headers=headers, data=body, multipart=multipart)
    assert response.status == status, (trace, path, response.status, response.text())
    return response


def click_response(page, name, suffix):
    with page.expect_response(lambda response: response.url.endswith(suffix) and response.request.method == 'POST',
                              timeout=30000) as pending:
        page.get_by_role('button', name=name, exact=True).click()
    response = pending.value
    assert response.ok, (name, response.status, response.text())
    return response


def workbench(browser, web, mock, output, event):
    task = event['task_id']
    url = '/operations/interlocks?taskId=' + quote(task)
    page = login(browser, web, 'dispatch', url)
    expect(page.get_by_role('heading', name='工单状态', exact=True)).to_be_visible(timeout=30000)
    summary = page.locator('.work-summary-grid')
    expect(summary.get_by_text('G-06', exact=True)).to_be_visible()
    expect(summary.locator('div').filter(has_text='最近一笔许可')).to_contain_text('已撤回')
    work_details = page.get_by_text('工单与关联记录', exact=True)
    work_details.click()
    expect(page.get_by_text(task, exact=True)).to_be_visible()
    work_details.click()
    alert_details = page.get_by_text('关联告警', exact=True)
    alert_details.click()
    expect(page.get_by_role('link', name='打开关联告警')).to_have_attribute(
        'href', '/alarms?eventId=' + event['event']['event_id'])
    alert_details.click()

    # 等待门到位与区域出清读数跨过有效期，再用页面查询刷新观察结果。
    deadline = monotonic() + 8
    while True:
        response = call(page, 'GET', '/interlocks/lines/G?taskId=' + task).json()
        conditions = {item['condition_key']: item for item in response['current_conditions']}
        if all(conditions[key].get('quality_code') == 'STALE' for key in ('DOOR_OPEN_LIMIT', 'ZONE_CLEAR')):
            break
        assert monotonic() < deadline, conditions
        page.wait_for_timeout(200)
    assert conditions['BRIDGE_STOPPED']['reason_code'] == 'SIGNAL_MISSING'
    page.get_by_role('button', name='查询工单', exact=True).click()
    signals = page.get_by_role('region', name='当前实测条件', exact=True)
    expect(signals.get_by_text('信号过期', exact=True)).to_have_count(2, timeout=30000)
    expect(signals.get_by_text('缺少信号', exact=True)).to_be_visible()
    door = signals.locator('details').filter(has_text='防护门开到位')
    door.locator('summary').click()
    expect(door.get_by_text('SIGNAL_STALE', exact=True)).to_be_visible()
    door.locator('summary').click()
    permits = page.get_by_role('region', name='许可及业务回执', exact=True)
    expect(permits.get_by_text('区域被占用', exact=True)).to_be_visible()
    old = next(p for p in response['permits'] if p['permit_id'] == event['permit_id'])
    assert old['permit_state'] == 'REVOKED' and old['recipient_ack_status'] == {'issue': 'RECEIVED', 'revocation': 'RECEIVED'}
    assert any(row.get('decision') == 'HOLD' and not row.get('permit_id') for row in response['events'])
    page.screenshot(path=output / '15-g06-revoked.png')
    recover_path = output / '15-recovery.json'
    recovery = json.loads(recover_path.read_text(encoding='utf-8')) if recover_path.exists() else seed(mock, 'recover-g06', event)
    save(output, '15-recovery', recovery)
    page.get_by_role('button', name='查询工单', exact=True).click()
    expect(summary.locator('div').filter(has_text='最近恢复复查')).to_contain_text('可重新申请 · 已停机', timeout=30000)
    expect(summary.locator('div').filter(has_text='最近一笔许可')).to_contain_text('已签发')
    expect(permits.get_by_text('已撤回', exact=True)).to_be_visible()
    after = call(page, 'GET', '/interlocks/lines/G?taskId=' + task).json()
    assert next(p for p in after['permits'] if p['permit_id'] == event['permit_id'])['permit_state'] == 'REVOKED'
    assert any(p['permit_id'] == recovery['newPermit']['permit_id'] for p in after['permits'])
    page.screenshot(path=output / '15-g06-recovered.png')
    all_lines = call(page, 'GET', '/interlocks/overview').json()['lines']
    assert [line['code'] for line in all_lines] == list('GTBC')
    checked = {}
    for line in all_lines:
        code = line['code']
        record = call(page, 'GET', '/interlocks/lines/' + code).json()
        assert record['task_id'] == line['recordedTaskId'] and record['data_source'] == 'RECORDED_SIMULATION'
        assert record['verified_gate_receipts']
        decisions = [e for e in record['events'] if e.get('event') == 'ASSESSMENT' and e.get('conditions')]
        completions = [e for e in record['events'] if e.get('event') == 'COMPLETED' and e.get('receipt_id')]
        assert decisions and completions, (code, record['events'][:2])
        page.get_by_role('button', name=code + ' ' + line['title'], exact=True).click()
        expect(page.get_by_text('归档仿真数据', exact=True)).to_be_visible(timeout=30000)
        work_details.click()
        expect(page.get_by_text(record['task_id'], exact=True)).to_be_visible()
        work_details.click()
        expect(page.get_by_text('逐动作判定与回执', exact=True)).to_be_visible()
        checked[code] = {'task_id': record['task_id'], 'gate_receipts': record['verified_gate_receipts'],
                         'resource_owners': record.get('resource_owners'), 'assessments': len(decisions),
                         'completion_receipts': len(completions), 'example_assessment': decisions[-1],
                         'example_receipt': completions[-1]}
    page.screenshot(path=output / '15-four-lines.png')
    save(output, '15-workbench', {'blocked': response, 'recovered': after, 'recorded_chains': checked})
    page.context.close()


def upload(page, file):
    with page.expect_response(lambda response: response.url.endswith('/mobile/attachments'), timeout=30000) as pending:
        page.locator('input[type=file]').set_input_files(str(file))
    response = pending.value
    assert response.ok, response.text()
    return response.json()


def mobile(browser, web, output, photo_path, event_id):
    desk = login(browser, web, 'dispatch', '/alarms?eventId=' + event_id)
    path = '/alerts/' + event_id
    current = call(desk, 'GET', path).json()
    if current['statusCode'] == 'PENDING_CONFIRM':
        call(desk, 'POST', path + '/confirm', body={})
        current = call(desk, 'POST', path + '/assign', body={'assignee': '王建国', 'limitMin': 30}).json()
    if current['statusCode'] == 'PENDING_PROCESS' and current.get('mobileStage') not in ('ACCEPTED', 'ARRIVED'):
        desk.reload(wait_until='domcontentloaded')
        overview = desk.locator('.alert-drawer-overview')
        expect(overview).to_contain_text(current['assignee'], timeout=30000)
        expect(overview).to_contain_text('等待现场处理')
        expect(overview.locator('time')).to_have_attribute('datetime', current['slaDeadline'])
        expect(overview.locator('.sla-indicator')).to_contain_text('剩余')
        desk.screenshot(path=output / '16-alert-overview.png')
    field = login(browser, web, 'field', '/mobile/alert/' + event_id, mobile=True)
    if current['statusCode'] in ('PENDING_REVIEW', 'CLOSED'):
        treatment = current
        reference = treatment['treatment']['photos'][0]
    else:
        if current['statusCode'] == 'PENDING_PROCESS':
            if current.get('mobileStage') not in ('ACCEPTED', 'ARRIVED'):
                click_response(field, '接单', '/accept')
            if current.get('mobileStage') != 'ARRIVED':
                click_response(field, '确认到场', '/arrive')
            click_response(field, '开始处理', '/start')
        else:
            assert current['statusCode'] == 'PROCESSING'
            field.get_by_role('button', name='继续现场处置', exact=True).click()
        field.get_by_role('button', name='人员已撤离', exact=True).click()
        field.get_by_placeholder('描述现场实际情况，如：人员已撤离、设备状态等').fill('模拟班组完成交接区现场清查')
        reference = upload(field, photo_path)
        submission = click_response(field, '提交处理结果', '/treatment')
        assert submission.request.post_data_json['photoIds'] == [reference['id']]
        treatment = submission.json()
        assert treatment['statusCode'] == 'PENDING_REVIEW'
    assert reference['uploaderId'] == 'accept-field' and reference['uploadedAt']
    assert treatment['treatment']['photos'][0]['id'] == reference['id']
    denied = call(field, 'POST', path + '/review', status=403, body={})
    review = login(browser, web, 'review', '/mobile/alert/' + event_id, mobile=True)
    review.set_viewport_size({'width': 320, 'height': 720})
    picture = review.locator('img').filter(visible=True).and_(review.get_by_alt_text(reference['name']))
    expect(picture).to_be_in_viewport(timeout=30000)
    review.wait_for_function('(name) => [...document.images].some(img => img.alt === name && img.naturalWidth > 0)', arg=reference['name'])
    expect(review.locator('.m-current-stage')).to_contain_text('等待安监复核' if treatment['statusCode'] != 'CLOSED' else '处置已办结')
    map_panel = review.locator('details').filter(has=review.get_by_text('模拟位置', exact=True))
    expect(map_panel).not_to_have_attribute('open', '')
    assert picture.bounding_box()['y'] < map_panel.bounding_box()['y']
    photo_url = path + '/photos/' + reference['id']
    readback = call(review, 'GET', photo_url)
    assert readback.headers['content-type'].split(';')[0] == 'image/jpeg'
    assert readback.body() == photo_path.read_bytes()
    picture.scroll_into_view_if_needed()
    review.screenshot(path=output / '17-photo-review.png')
    closed = treatment if treatment['statusCode'] == 'CLOSED' else click_response(review, '复核通过并关闭', '/review').json()
    assert closed['statusCode'] == 'CLOSED' and closed['treatment']['photos'][0]['id'] == reference['id']

    report_checkpoint = output / '17-report-checkpoint.json'
    if report_checkpoint.exists():
        saved = json.loads(report_checkpoint.read_text(encoding='utf-8'))
        report, report_payload, reported_photo = saved['report'], saved['payload'], saved['photo']
        hazard = login(browser, web, 'field', '/mobile/alert/' + report['id'], mobile=True)
    else:
        hazard = login(browser, web, 'field', '/mobile/hazards', mobile=True)
        hazard.get_by_label('区域', exact=True).fill('REBAR_HANDOVER')
        hazard.get_by_label('设备编号', exact=True).fill('CR-02')
        hazard.get_by_role('combobox').select_option(label='设备安全隐患')
        hazard.get_by_label('现场情况', exact=True).fill('本机模拟样例，交接区警示标识需要检查')
        reported_photo = upload(hazard, photo_path)
        report_response = click_response(hazard, '提交异常填报', '/mobile/hazards')
        report, report_payload = report_response.json(), report_response.request.post_data_json
        save(output, '17-report-checkpoint', {'report': report, 'payload': report_payload, 'photo': reported_photo})
    assert report['statusCode'] == 'PENDING_CONFIRM' and report['source'] == '现场上报'
    assert report['evidence']['photos'][0]['id'] == reported_photo['id']
    expect(hazard.get_by_text('待确认', exact=True)).to_be_visible(timeout=30000)
    expect(hazard.get_by_role('button', name='接单', exact=True)).to_have_count(0)
    hazard.screenshot(path=output / '17-hazard-reported.png')
    duplicate = call(hazard, 'POST', '/mobile/hazards', body=report_payload).json()
    assert duplicate['id'] == report['id']
    desk_report = call(desk, 'GET', '/alerts/' + report['id']).json()
    assert desk_report['evidence']['photos'][0]['id'] == reported_photo['id']
    cross_event = call(desk, 'GET', '/alerts/' + report['id'] + '/photos/' + reference['id'], status=404)
    viewer = login(browser, web, 'viewer', '/mobile/alert/' + event_id, mobile=True)
    expect(viewer.locator('.m-current-stage')).to_contain_text('处置已办结', timeout=30000)
    expect(viewer.get_by_role('button', name='复核通过并关闭', exact=True)).to_have_count(0)
    denied_upload = call(viewer, 'POST', '/mobile/attachments', status=403, multipart={
        'file': {'name': photo_path.name, 'mimeType': 'image/jpeg', 'buffer': photo_path.read_bytes()}})
    denied_report = call(viewer, 'POST', '/mobile/hazards', status=403, body=report_payload)
    save(output, '17-mobile', {'treatment': treatment, 'photo_sha256': hashlib.sha256(readback.body()).hexdigest(),
                               'closed': closed, 'new_report': report, 'duplicate_event_id': duplicate['id'],
                               'denied': {'field_review': denied.status, 'unrelated_photo': cross_event.status,
                                          'readonly_upload': denied_upload.status, 'readonly_report': denied_report.status}})
    for page in (desk, field, review, viewer, hazard):
        page.context.close()


def ledger(browser, web, output, g06):
    event_id = g06['event']['event_id']
    page = login(browser, web, 'review', '/alarms?eventId=' + event_id)
    drawer = page.locator('.alert-detail-drawer')
    expect(drawer.locator('.alert-drawer-header p')).to_contain_text(event_id, timeout=30000)
    path = '/alerts/' + event_id
    alert = call(page, 'GET', path).json()
    if alert['statusCode'] == 'PENDING_CONFIRM' and (output / '17-mobile.json').exists():
        saved = json.loads((output / '17-mobile.json').read_text(encoding='utf-8'))['closed']
        assert saved['id'] == event_id
        dispatch = login(browser, web, 'dispatch', '/alarms')
        field = login(browser, web, 'field', '/mobile/home', mobile=True)
        call(dispatch, 'POST', path + '/confirm', body={})
        call(dispatch, 'POST', path + '/assign', body={'assignee': saved['assignee'], 'limitMin': 30})
        call(field, 'POST', '/mobile/incidents/' + event_id + '/accept', body={})
        call(field, 'POST', '/mobile/incidents/' + event_id + '/arrive', body={})
        call(field, 'POST', path + '/start', body={})
        prior = saved['treatment']
        call(field, 'POST', path + '/treatment', body={'measures': prior['measures'], 'result': prior['result'],
             'note': prior.get('note'), 'photoIds': [photo['id'] for photo in prior['photos']]})
        closed = call(page, 'POST', path + '/review', body={'note': saved.get('reviewNote')}).json()
        assert closed['statusCode'] == 'CLOSED'
        save(output, '16-replayed-handling', closed)
        dispatch.context.close()
        field.context.close()
        page.reload(wait_until='domcontentloaded')
        expect(drawer.locator('.alert-drawer-header p')).to_contain_text(event_id, timeout=30000)
    pack_file = output / '16-review-pack.json'
    if not pack_file.exists():
        drawer.get_by_role('button', name='四要素复盘', exact=True).click()
        for title in ('工单时序', '设备触发快照', '告警处置与复核', '视频索引'):
            expect(drawer.get_by_text(title, exact=True)).to_be_visible(timeout=30000)
        drawer.get_by_text('视频索引', exact=True).click()
        expect(drawer.get_by_text('CAM-04', exact=False).first).to_be_visible()
        with page.expect_download() as download:
            drawer.get_by_role('button', name='导出复盘 JSON', exact=True).click()
        download.value.save_as(str(pack_file))
        drawer.get_by_text('视频索引', exact=True).scroll_into_view_if_needed()
        page.screenshot(path=output / '16-review.png')
    pack = json.loads(pack_file.read_text(encoding='utf-8'))
    assert pack['eventId'] == event_id
    assert pack['workOrder']['data']['task_id'] == g06['task_id']
    assert pack['workOrder']['data']['psms_timeline_status'] == 'MATCHED'
    snapshot = pack['deviceSnapshot']['data']
    assert snapshot['permitId'] == g06['permit_id'] and any(e.get('reason_code') == 'ZONE_OCCUPIED' for e in snapshot['conditions'])
    assert pack['handling']['data']['status'] == '已关闭'
    assert {item['cameraId']: item['status'] for item in pack['videoIndex']['data']['cameras']} == {
        'CAM-04': 'AVAILABLE', 'CAM-05': 'UNAVAILABLE'}
    drawer.get_by_role('button', name='关闭', exact=True).click()
    device = pack['deviceCode']
    at = datetime.fromisoformat(pack['occurredAt']).astimezone(timezone(timedelta(hours=8)))
    start, end = at - timedelta(minutes=3), at + timedelta(minutes=3)
    query = {'deviceCode': device, 'eventType': '围栏触发', 'from': start.isoformat(), 'to': end.isoformat()}
    page.get_by_label('设备编号', exact=True).fill(device)
    page.locator('input[type=datetime-local]').nth(0).fill(start.strftime('%Y-%m-%dT%H:%M'))
    page.locator('input[type=datetime-local]').nth(1).fill(end.strftime('%Y-%m-%dT%H:%M'))
    page.locator('label').filter(has_text='告警类型').locator('.el-select').click()
    page.get_by_role('option', name='围栏触发', exact=True).click()
    expect(page.locator('tbody').get_by_text(event_id, exact=True)).to_be_visible(timeout=30000)
    with page.expect_download() as download:
        page.get_by_role('button', name='导出台账', exact=True).click()
    csv_path = output / '16-alert-ledger.csv'
    download.value.save_as(str(csv_path))
    with csv_path.open(encoding='utf-8-sig', newline='') as file:
        rows = list(csv.DictReader(file))
    assert len(rows) == 1 and rows[0]['事件号'] == event_id and rows[0]['状态'] == '已关闭', rows
    good = call(page, 'GET', '/alerts?' + urlencode(query)).json()
    assert [item['id'] for item in good['list']] == [event_id]
    for changed in ({'deviceCode': device + '-WRONG'}, {'eventType': '设备安全隐患'},
                    {'from': (at + timedelta(hours=1)).isoformat(), 'to': (at + timedelta(hours=2)).isoformat()}):
        assert call(page, 'GET', '/alerts?' + urlencode({**query, **changed})).json()['total'] == 0
    viewer = login(browser, web, 'viewer', '/alarms')
    denied = call(viewer, 'GET', '/alerts/export', status=403)
    save(output, '16-ledger-filter', {'query': query, 'export_event': event_id, 'matched': good['total'],
                                    'excluded_by_device_type_time': True, 'readonly_export': denied.status})
    viewer.context.close()
    page.context.close()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--web-port', type=int, default=17892)
    parser.add_argument('--mock-port', type=int, default=17891)
    parser.add_argument('--output', required=True, type=Path)
    parser.add_argument('--photo', required=True, type=Path)
    parser.add_argument('--item', type=int, choices=(15, 16, 17))
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=True)
    web, mock = f'http://127.0.0.1:{args.web_port}', f'http://127.0.0.1:{args.mock_port}'
    checkpoint = args.output / '15-g06.json'
    if checkpoint.exists():
        g06 = json.loads(checkpoint.read_text(encoding='utf-8'))
    else:
        g06 = seed(mock, 'run-g06')
        save(args.output, '15-g06', g06)
    with sync_playwright() as playwright:
        browser = playwright.chromium.launch()
        if args.item in (None, 15) and not (args.output / '15-workbench.json').is_file():
            workbench(browser, web, mock, args.output, g06)
        if args.item in (None, 17) and not (args.output / '17-mobile.json').is_file():
            mobile(browser, web, args.output, args.photo, g06['event']['event_id'])
        if args.item in (None, 16) and not (args.output / '16-ledger-filter.json').is_file():
            ledger(browser, web, args.output, g06)
        browser.close()
    selected = str(args.item) if args.item else '15–17'
    print('SCS item ' + selected + ' passed for ' + g06['task_id'] + ' and ' + g06['event']['event_id'], flush=True)


if __name__ == '__main__':
    main()
