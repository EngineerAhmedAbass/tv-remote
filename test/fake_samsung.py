"""تليفزيون سامسونج وهمي (Tizen) لتجربة SamsungClient على الكمبيوتر.

التشغيل: python3 -I fake_samsung.py <workdir> [--reject] [--no-upnp]
- http://:8001/api/v2/  وصف الجهاز
- ws://:8001 و wss://:8002 /api/v2/channels/samsung.remote.control  (أول مرة: "رسالة" بتتوافق بعد 3 ثواني)
- http://:9197/upnp/control/RenderingControl1  الصوت
بيكتب كل اللي وصله في <workdir>/sam.log
"""
import asyncio, base64, datetime, json, os, re, ssl, sys, threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse, parse_qs

import websockets
from websockets.http11 import Response
from websockets.datastructures import Headers
from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import rsa
from cryptography.x509.oid import NameOID

WORK = sys.argv[1]
REJECT = "--reject" in sys.argv
NO_UPNP = "--no-upnp" in sys.argv
LOG = open(os.path.join(WORK, "sam.log"), "a", buffering=1)
TOKEN = "11223344"
vol = {"v": 12, "m": 0}
PNG = base64.b64encode(bytes.fromhex("89504e470d0a1a0a0000000d4948445200000001000000010806000000"
                                     "1f15c4890000000d49444154789c6360f8cf000000030101" "00c9fe92ef0000000049454e44ae426082")).decode()
INFO = {"device": {"name": "[TV] Samsung Q60 Series (55)", "modelName": "QA55Q60TAUXZN", "wifiMac": "64:1c:ae:00:11:22",
                   "PowerState": "on", "TokenAuthSupport": "true", "type": "Samsung SmartTV"},
        "name": "[TV] Samsung Q60 Series (55)", "type": "Samsung SmartTV", "version": "2.0.25"}
APPS = [{"appId": "111299001912", "app_type": 2, "icon": "/opt/share/webappservice/apps_icon/FirstScreen/111299001912/250x250.png", "name": "YouTube"},
        {"appId": "3201907018807", "app_type": 2, "icon": "/opt/share/webappservice/apps_icon/FirstScreen/3201907018807/250x250.png", "name": "Netflix"},
        {"appId": "org.tizen.browser", "app_type": 4, "icon": "/opt/share/webappservice/apps_icon/FirstScreen/org.tizen.browser/250x250.png", "name": "Internet"}]


def log(*a):
    print(*a, file=LOG)


def tls_ctx():
    key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "SmartViewSDK")])
    now = datetime.datetime.now(datetime.timezone.utc)
    cert = (x509.CertificateBuilder().subject_name(name).issuer_name(name).public_key(key.public_key())
            .serial_number(1).not_valid_before(now - datetime.timedelta(days=1))
            .not_valid_after(now + datetime.timedelta(days=30)).sign(key, hashes.SHA256()))
    pem = os.path.join(WORK, "sam.pem")
    open(pem, "wb").write(cert.public_bytes(serialization.Encoding.PEM) + key.private_bytes(
        serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8, serialization.NoEncryption()))
    c = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    c.load_cert_chain(pem)
    return c


def http_info(connection, request):
    if request.path.startswith("/api/v2/channels/"):
        return None  # WebSocket
    if request.path.rstrip("/") == "/api/v2":
        return Response(200, "OK", Headers([("Content-Type", "application/json")]), json.dumps(INFO).encode())
    return Response(404, "Not Found", Headers(), b"")


async def channel(ws):
    path = ws.request.path
    q = parse_qs(urlparse(path).query)
    name = base64.b64decode(q.get("name", [""])[0]).decode()
    token = q.get("token", [""])[0]
    tls = ws.local_address[1] == 8002
    log("CONNECT", "wss" if tls else "ws", name, "token=" + token)
    if tls and token != TOKEN:
        log("PROMPT shown on TV")
        await asyncio.sleep(3)
        if REJECT:
            log("USER REJECTED")
            await ws.send(json.dumps({"event": "ms.channel.unauthorized"}))
            await ws.close()
            return
        log("USER ALLOWED")
    data = {"id": "abc", "clients": []}
    if tls:
        data["token"] = TOKEN
    await ws.send(json.dumps({"event": "ms.channel.connect", "data": data}))
    async for raw in ws:
        m = json.loads(raw)
        p = m.get("params", {})
        if m.get("method") == "ms.remote.control":
            t = p.get("TypeOfRemote")
            if t == "SendInputString":
                log("TEXT", base64.b64decode(p["Cmd"]).decode())
            else:
                log("REMOTE", t, p.get("Cmd"), p.get("DataOfCmd"))
                if p.get("DataOfCmd") == "KEY_VOLUP":
                    vol["v"] += 1
        elif m.get("method") == "ms.channel.emit":
            ev = p.get("event")
            log("EMIT", ev, json.dumps(p.get("data"), ensure_ascii=False))
            if ev == "ed.installedApp.get":
                await ws.send(json.dumps({"event": "ed.installedApp.get", "data": {"data": APPS}, "from": "host"}))
            elif ev == "ed.apps.icon":
                await ws.send(json.dumps({"event": "ed.apps.icon", "data": {"iconPath": p["data"]["iconPath"], "imageBase64": PNG}}))
        if m.get("method") == "ms.remote.control" and p.get("DataOfCmd") == "KEY_SEARCH":
            await ws.send(json.dumps({"event": "ms.remote.imeStart"}))


class Upnp(BaseHTTPRequestHandler):
    def do_POST(self):
        body = self.rfile.read(int(self.headers.get("Content-Length", 0))).decode()
        act = self.headers.get("SOAPACTION", "")
        if NO_UPNP:
            self.send_response(500); self.end_headers(); return
        if "SetVolume" in act:
            vol["v"] = int(re.search(r"<DesiredVolume>(\d+)", body).group(1)); log("UPNP SetVolume", vol["v"]); out = "<u:SetVolumeResponse/>"
        elif "GetVolume" in act:
            out = "<CurrentVolume>%d</CurrentVolume>" % vol["v"]
        elif "GetMute" in act:
            out = "<CurrentMute>%d</CurrentMute>" % vol["m"]
        else:
            out = ""
        b = ("<s:Envelope><s:Body>%s</s:Body></s:Envelope>" % out).encode()
        self.send_response(200); self.send_header("Content-Length", str(len(b))); self.end_headers(); self.wfile.write(b)

    def log_message(self, *a):
        pass


async def main():
    threading.Thread(target=ThreadingHTTPServer(("127.0.0.1", 9197), Upnp).serve_forever, daemon=True).start()
    async with websockets.serve(channel, "127.0.0.1", 8001, process_request=http_info), \
            websockets.serve(channel, "127.0.0.1", 8002, ssl=tls_ctx()):
        log("ready")
        await asyncio.Future()

asyncio.run(main())
