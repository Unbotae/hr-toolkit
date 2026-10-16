"""Loopback-only acceptance against the built JAR; never touches deployed systems."""
import argparse
import base64
import hashlib
import http.cookiejar
import json
import os
from pathlib import Path
import secrets
import socket
import subprocess
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--java', required=True)
    args = parser.parse_args()
    project = Path(__file__).resolve().parents[2]
    run = project / 'tools/lab/evidence' / ('usage-native-' + time.strftime('%Y%m%d-%H%M%S'))
    run.mkdir(parents=True)
    work = run / 'work'
    uploads = work / 'uploads'
    uploads.mkdir(parents=True)
    logs = run / 'application-logs/error'
    logs.mkdir(parents=True)
    private_value = 'PRIVATE-BUSINESS-' + secrets.token_hex(8)
    (logs / 'longshine.error.log').write_text('first line\n' + private_value + '\n', encoding='utf-8')
    (logs / 'longshine.error.2026-10-15.0.log').write_text(private_value + '\n', encoding='utf-8')
    application = run / 'application.yml'
    application.write_text(json.dumps({'spring': {'datasource': {'url': 'jdbc:dm://127.0.0.1:1/LOCAL',
        'username': 'LOCAL', 'password': 'unused-local-only'}},
        'logging': {'file': {'path': str(logs.parent)}}}), encoding='utf-8')
    password = secrets.token_urlsafe(20)
    secondary = secrets.token_urlsafe(20)
    salt = secrets.token_bytes(16)
    config = {'version': 1, 'instanceId': str(uuid.uuid4()),
        'login': {'username': 'admin', 'password': password}, 'initializationState': 'READY',
        'initialization': {'applicationName': 'Local usage acceptance', 'middlewareType': 'OTHER',
            'applicationConfigPath': str(application), 'applicationConfigFingerprint': hashlib.sha256(application.read_bytes()).hexdigest(),
            'bindingVerified': True, 'databaseType': 'DM', 'logDirectory': str(logs.parent), 'logSourcePath': 'logging.file.path',
            'database': {'type': 'DM', 'host': '127.0.0.1', 'port': 1, 'database': 'LOCAL', 'username': 'LOCAL', 'password': 'unused-local-only'},
            'paths': {'uploadDirectory': str(uploads), 'backupDirectory': str(work/'backups'),
                'packageDirectory': str(work/'packages'), 'injectionDirectory': str(work/'packages/injected'),
                'workDirectoriesVerified': True},
            'security': {'secondaryPasswordSalt': base64.b64encode(salt).decode(),
                'secondaryPasswordHash': base64.b64encode(hashlib.pbkdf2_hmac('sha256', secondary.encode(), salt, 120000)).decode(),
                'iterations': 120000}}}
    config_path = run / 'hr-toolkit.yml'
    config_path.write_text(json.dumps(config), encoding='utf-8')
    with socket.socket() as sock:
        sock.bind(('127.0.0.1', 0))
        port = sock.getsockname()[1]
    origin = 'http://127.0.0.1:%d/hr-toolkit' % port
    jar = project / 'target/hr-toolkit-console.jar'
    jar_sha = hashlib.sha256(jar.read_bytes()).hexdigest()
    output = run / 'bootstrap.log'
    processes = []
    checks = []
    windows = os.name == 'nt'

    def launch():
        stream = output.open('ab')
        process = subprocess.Popen([args.java, '-Dfile.encoding=UTF-8', '-DHR_TOOLKIT_LOG_DIR='+str(run/'logs'),
            '-Xms64m', '-Xmx192m', '-jar', str(jar), '--host=127.0.0.1', '--port='+str(port),
            '--base-path=/hr-toolkit', '--config='+str(config_path), '--work-dir='+str(work)],
            cwd=run, stdout=stream, stderr=subprocess.STDOUT,
            creationflags=subprocess.CREATE_NO_WINDOW if windows else 0)
        stream.close()
        processes.append(process)
        for _ in range(120):
            if process.poll() is not None:
                raise RuntimeError('Local JAR exited; inspect ' + str(output))
            try:
                with urllib.request.urlopen(origin+'/api/health', timeout=1) as response:
                    if json.load(response)['status'] == 'UP': return process
            except (OSError, ValueError): pass
            time.sleep(.25)
        raise RuntimeError('Local JAR startup timeout')

    cookies = http.cookiejar.CookieJar()
    opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(cookies), urllib.request.ProxyHandler({}))
    csrf = token = None
    def request(method, path, data=None, expected=200, risk=False):
        assert origin.startswith('http://127.0.0.1:')
        headers = {'Content-Type': 'application/json'}
        if csrf: headers['X-CSRF-Token'] = csrf
        if risk:
            headers.update({'X-Unlock-Token': token, 'X-Browser-Window-Id': 'local-usage-window'})
        body = json.dumps(data).encode() if isinstance(data, dict) else data
        req = urllib.request.Request(origin+path, body, headers, method=method)
        try:
            with opener.open(req, timeout=20) as response: code, raw = response.status, response.read()
        except urllib.error.HTTPError as error: code, raw = error.code, error.read()
        assert code == expected, (method, path.split('?')[0], code, raw[:200])
        try: return json.loads(raw)
        except ValueError: return raw

    def login():
        nonlocal csrf, token
        session = request('POST', '/api/auth/login', {'username': 'admin', 'password': password})
        csrf = session['csrfToken']
        token = request('POST','/api/security/unlock', {'windowId':'local-usage-window','password':secondary})['unlockToken']

    def events():
        values=[]
        for file in sorted((run/'logs/usage').glob('*.jsonl')):
            values.extend(json.loads(line) for line in file.read_bytes().splitlines(keepends=True) if line.endswith(b'\n'))
        return values

    def await_events(count):
        for _ in range(150):
            try:
                values=events()
                if len(values)>=count:return values
            except (UnicodeDecodeError,json.JSONDecodeError):pass
            time.sleep(.02)
        raise AssertionError('usage completion timeout: expected '+str(count))

    try:
        process = launch()
        login()
        for _ in range(3):
            request('GET','/api/bootstrap')
            request('GET','/api/files?'+urllib.parse.urlencode({'path':str(uploads)}))
            request('GET','/api/logs/sources')
        assert not events()
        checks.append('navigation/polling/auth do not generate usage events')
        request('GET','/api/files/%GG',expected=400)
        assert not events()
        checks.append('malformed URI still returns a normal 400 response without usage side effects')
        payload=('本机真实上传\n'+private_value).encode('utf-8')
        upload=request('POST','/api/files/upload/init', {'directory':str(uploads),'name':'acceptance.txt','size':len(payload),'overwrite':False},risk=True)
        for offset in range(0,len(payload),9):
            request('POST','/api/files/upload/'+upload['id']+'/chunk?offset='+str(offset),payload[offset:offset+9],risk=True)
        assert not events()
        request('POST','/api/files/upload/'+upload['id']+'/complete',{},risk=True)
        assert len(events())==1 and events()[0]['result']=='SUCCEEDED'
        assert (uploads/'acceptance.txt').read_bytes()==payload
        checks.append('real multipart upload creates exactly one final event')
        raw=request('GET','/api/files/download?'+urllib.parse.urlencode({'path':str(uploads/'acceptance.txt')}),risk=True)
        assert raw==payload
        for _ in range(100):
            if len(events())==2:break
            time.sleep(.01)
        assert len(events())==2 and events()[-1]['details']['sizeBytes']==len(payload)
        checks.append('real file download matches bytes and records one transfer result')
        request('POST','/api/files/rename',{'path':str(uploads/'missing.txt'),'newName':'next.txt'},expected=400,risk=True)
        failed=await_events(3)
        assert len(failed)==3 and failed[-1]['result']=='FAILED'
        request('POST','/api/files/rename',{'path':str(uploads/'acceptance.txt'),'newName':'next.txt'},expected=403)
        rejected=await_events(4)
        assert len(rejected)==4 and rejected[-1]['result']=='REJECTED'
        checks.append('validation failure and secondary-password rejection retain accurate results')
        search=request('POST','/api/logs/search',{'type':'error','dateFrom':'2026-10-15','dateTo':'2026-10-16','keyword':private_value})
        for _ in range(200):
            state=request('GET','/api/logs/search/'+search['id'])
            if state['state']!='RUNNING' and len(events())>=5:break
            time.sleep(.02)
        assert len(events())==5 and events()[-1]['result']=='SUCCEEDED'
        for _ in range(4):request('GET','/api/logs/search/'+search['id'])
        assert len(events())==5
        checks.append('asynchronous search records completion once and excludes polling')
        text=json.dumps(events(),ensure_ascii=False)
        assert all(value not in text for value in (password,secondary,private_value,csrf,token,'unused-local-only'))
        checks.append('usage contains no submitted credentials/content/query keyword/cookies')
        interrupted_file=uploads/'download-abort.bin'
        with interrupted_file.open('wb') as stream:
            for _ in range(512):stream.write(b'x'*65536)
        download=urllib.request.Request(origin+'/api/files/download?'+urllib.parse.urlencode({'path':str(interrupted_file)}),
            headers={'X-CSRF-Token':csrf,'X-Unlock-Token':token,'X-Browser-Window-Id':'local-usage-window'})
        with opener.open(download,timeout=20) as response:
            assert response.read(1024)==b'x'*1024
        interrupted=await_events(6)
        assert len(interrupted)==6 and interrupted[-1]['result']=='INTERRUPTED',interrupted[-1]
        interrupted_file.unlink()
        checks.append('actual client disconnect interrupts large download instead of recording success')
        before=events()
        process.terminate();process.wait(timeout=20)
        partial=sorted((run/'logs/usage').glob('*.jsonl'))[-1]
        interrupted_content=partial.read_bytes()+b'{"schema":1,"unfinished":'
        partial.write_bytes(interrupted_content)
        launch();login()
        assert events()==before
        checks.append('actual JAR restart preserves events without replaying old execution records')
        request('POST','/api/files/rename',{'path':str(uploads/'acceptance.txt'),'newName':'after-restart.txt'},risk=True)
        resumed=await_events(7)
        assert len(resumed)==7 and resumed[-1]['result']=='SUCCEEDED'
        assert partial.read_bytes()==interrupted_content
        assert len(list((run/'logs/usage').glob('*.jsonl')))==2
        before=resumed
        checks.append('restart after an interrupted last line keeps old bytes and writes a valid new segment')
        usage_dir=run/'logs/usage'
        saved=run/'logs/usage.saved'
        usage_dir.rename(saved);usage_dir.write_text('blocked journal path',encoding='ascii')
        request('POST','/api/files/rename',{'path':str(uploads/'after-restart.txt'),'newName':'renamed.txt'},risk=True)
        assert (uploads/'renamed.txt').read_bytes()==payload
        for _ in range(100):
            if 'Usage journal write failed' in output.read_text(encoding='utf-8',errors='replace'):break
            time.sleep(.02)
        assert 'Usage journal write failed' in output.read_text(encoding='utf-8',errors='replace')
        usage_dir.unlink();saved.rename(usage_dir)
        checks.append('unavailable journal emits runtime warning but real rename still succeeds')
        result={'status':'PASSED','checks':checks,'count':len(checks),'jarSha256':jar_sha,'origin':origin,
                'events':before,'remoteContacted':False,'runtime':args.java}
        (run/'result.json').write_text(json.dumps(result,ensure_ascii=False,indent=2),encoding='utf-8')
        print(json.dumps({'status':'PASSED','count':len(checks),'evidence':str(run),'jarSha256':jar_sha},ensure_ascii=False))
    finally:
        for process in processes:
            if process.poll() is None:
                process.terminate()
                process.wait(timeout=20)


if __name__=='__main__':main()
