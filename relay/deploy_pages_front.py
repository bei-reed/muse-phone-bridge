import json, os, sys, urllib.request, urllib.error, uuid
sys.path.insert(0, "/opt/muse/skills/custom-connector-setup/bin")
from dynamic_credentials import add_surrogate_to_request, read_json_response
API="https://api.cloudflare.com/client/v4"
PROJECT="muse-bridge-relay"
WORKER_SRC=os.path.expanduser("~/workspace/allinone/muse-bridge-noroot/relay/pages-front/_worker.js")

def opener():
    handlers=[]
    proxy=os.environ.get("HTTPS_PROXY") or os.environ.get("https_proxy")
    if proxy:
        from urllib.parse import urlparse,unquote
        p=urlparse(proxy)
        handlers.append(urllib.request.ProxyHandler({"https":f"http://{p.hostname}:{p.port}"}))
        if p.username:
            mgr=urllib.request.HTTPPasswordMgrWithDefaultRealm()
            mgr.add_password(None,f"http://{p.hostname}:{p.port}",unquote(p.username),unquote(p.password or ""))
            handlers.append(urllib.request.HTTPBasicAuthHandler(mgr))
    return urllib.request.build_opener(*handlers)

def call(method,path,body=None,ctype="application/json"):
    req=urllib.request.Request(API+path,method=method)
    if body is not None:
        req.data=body if isinstance(body,bytes) else json.dumps(body).encode()
        req.add_header("Content-Type",ctype)
    add_surrogate_to_request(req,"custom.cloudflare",allowed_hosts=["api.cloudflare.com"])
    try:
        with opener().open(req,timeout=90) as r:
            return r.status, read_json_response(r)
    except urllib.error.HTTPError as e:
        return e.code, {"success":False,"body":e.read().decode(errors="replace")[:1200]}

acct=call("GET","/accounts")[1]["result"][0]; aid=acct["id"]
print("account",acct["name"])
# create project if absent
st,res=call("GET",f"/accounts/{aid}/pages/projects/{PROJECT}")
print("get project",st,res.get("success"))
if not res.get("success"):
    cfg={"name":PROJECT,"production_branch":"main",
         "deployment_configs":{
           "production":{"services":{"RELAY":{"service":"muse-bridge-relay"}}},
           "preview":{"services":{"RELAY":{"service":"muse-bridge-relay"}}}}}
    st,res=call("POST",f"/accounts/{aid}/pages/projects",cfg)
    print("create project",st,json.dumps(res)[:800])
    if not res.get("success"): sys.exit(1)
else:
    # ensure service binding present via PATCH
    cfg={"deployment_configs":{
           "production":{"services":{"RELAY":{"service":"muse-bridge-relay"}}},
           "preview":{"services":{"RELAY":{"service":"muse-bridge-relay"}}}}}
    st,res=call("PATCH",f"/accounts/{aid}/pages/projects/{PROJECT}",cfg)
    print("patch project",st,res.get("success"), json.dumps(res)[:400])
proj=call("GET",f"/accounts/{aid}/pages/projects/{PROJECT}")[1].get("result") or {}
print("subdomain",proj.get("subdomain"))
print("deployment_configs",json.dumps(proj.get("deployment_configs"))[:600])

# direct upload deployment with _worker.bundle (multipart inside multipart)
source=open(WORKER_SRC).read()
inner_b=uuid.uuid4().hex
inner=(f"--{inner_b}\r\nContent-Disposition: form-data; name=\"metadata\"\r\n"
       f"Content-Type: application/json\r\n\r\n{json.dumps({'main_module':'_worker.js'})}\r\n"
       f"--{inner_b}\r\nContent-Disposition: form-data; name=\"_worker.js\"; filename=\"_worker.js\"\r\n"
       f"Content-Type: application/javascript+module\r\n\r\n{source}\r\n"
       f"--{inner_b}--\r\n").encode()
outer_b=uuid.uuid4().hex
parts=[]
def field(name,value,ctype=None,filename=None):
    h=f"--{outer_b}\r\nContent-Disposition: form-data; name=\"{name}\""
    if filename: h+=f"; filename=\"{filename}\""
    h+="\r\n"
    if ctype: h+=f"Content-Type: {ctype}\r\n"
    h+="\r\n"
    return h.encode()+(value if isinstance(value,bytes) else value.encode())+b"\r\n"
parts.append(field("manifest","{}"))
parts.append(field("branch","main"))
parts.append(field("_worker.bundle",inner,f"multipart/form-data; boundary={inner_b}","_worker.bundle"))
body=b"".join(parts)+f"--{outer_b}--\r\n".encode()
st,res=call("POST",f"/accounts/{aid}/pages/projects/{PROJECT}/deployments",body,f"multipart/form-data; boundary={outer_b}")
print("deploy",st,json.dumps(res)[:1200])
