#!/usr/bin/env python3
"""Check a newly installed, disposable deployment; never use on a user's instance."""
import argparse
import json
import re
import secrets
import sys
import time
import urllib.request

parser = argparse.ArgumentParser()
parser.add_argument("--backend", default="http://127.0.0.1:16365")
parser.add_argument("--frontend", default="http://127.0.0.1:16366")
args = parser.parse_args()
http = urllib.request.build_opener(urllib.request.ProxyHandler({}))

def api(route, body, token=None):
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = token
    request = urllib.request.Request(args.backend + "/api/v1/" + route,
        data=json.dumps(body).encode(), headers=headers)
    with http.open(request, timeout=30) as response:
        return json.load(response)

def admin_login(password, *, require_change):
    result = api("user/login", {"username": "admin_user", "password": password})
    if result.get("code") != 0:
        raise SystemExit("Administrator login failed")
    data = result["data"]
    if data.get("requirePasswordChange") is not require_change or not data.get("token"):
        raise SystemExit("Unexpected administrator initialization state or missing token")
    return data["token"]

credential = sys.stdin.buffer.read(66)
if not re.fullmatch(rb"[0-9a-f]{64}\n?", credential):
    raise SystemExit("Expected the installer's temporary administrator password on stdin")
initial_password = credential.rstrip(b"\n").decode("ascii")

for attempt in range(150):
    try:
        with http.open(args.backend + "/flow/test", timeout=3) as response:
            if response.status == 200:
                break
    except Exception:
        pass
    time.sleep(1)
else:
    raise SystemExit("Backend did not become ready")
for attempt in range(30):
    try:
        with http.open(args.frontend + "/", timeout=3) as response:
            if not (b"FluxChain" in response.read()):
                raise SystemExit("Frontend title was not rebranded")
            break
    except (OSError, TimeoutError):
        time.sleep(1)
else:
    raise SystemExit("Frontend did not become ready")
initial_token = admin_login(initial_password, require_change=True)
new_password = secrets.token_hex(32)
result = api("user/updatePassword", {
    "newUsername": "admin_user",
    "currentPassword": initial_password,
    "newPassword": new_password,
    "confirmPassword": new_password,
}, initial_token)
if result.get("code") != 0:
    raise SystemExit("First administrator password change failed")
token = admin_login(new_password, require_change=False)
print("PASS first administrator password change and fresh login")
result = api("config/get", {"name": "app_name"}, token)
if not (result.get("code") == 0 and result["data"]["value"] == "FluxChain"):
    raise SystemExit("Default site name differs")
print("PASS clean install frontend, administrator login and default site name")
for kind in ["SLIDER", "WORD_IMAGE_CLICK", "ROTATE", "CONCAT"]:
    if api("config/update-single", {"name": "captcha_type", "value": kind}, token)["code"] != 0:
        raise SystemExit("Captcha mode could not be selected: " + kind)
    generated = api("captcha/generate", {}, token)
    if not (generated.get("id")):
        raise SystemExit("Captcha identifier missing: " + kind)
    data = generated.get("captcha")
    if not (isinstance(data, dict) and data.get("type") == kind):
        raise SystemExit("Captcha payload missing: " + kind)
    if not (data.get("backgroundImage")):
        raise SystemExit("Captcha background image missing: " + kind)
    print("PASS captcha image generation:", kind)
if api("config/update-single", {"name": "captcha_type", "value": "RANDOM"}, token)["code"] != 0:
    raise SystemExit("Could not restore RANDOM captcha mode")
print("All fresh deployment checks passed; RANDOM captcha mode restored")
