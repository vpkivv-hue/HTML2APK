import glob
import html
import json
import os
import re
import shutil
import subprocess
import sys
import zipfile

job = sys.argv[1]
params = json.load(open(os.path.join(job, "params.json"), encoding="utf-8"))
name, pkg = params["name"], params["pkg"]
vname, vcode = params["versionName"], int(params["versionCode"])

# ---- unzip (with zip-slip guard) ----
shutil.rmtree("work", ignore_errors=True)
raw = os.path.join("work", "raw")
os.makedirs(raw)
with zipfile.ZipFile(os.path.join(job, "project.zip")) as z:
    for n in z.namelist():
        if n.startswith("/") or ".." in n.replace("\\", "/").split("/"):
            sys.exit("unsafe path in zip: " + n)
    z.extractall(raw)

# ---- project root = shallowest dir with settings.gradle(.kts) ----
roots = []
for dp, dn, fn in os.walk(raw):
    if "settings.gradle" in fn or "settings.gradle.kts" in fn:
        roots.append(dp)
if not roots:
    sys.exit("settings.gradle / settings.gradle.kts not found in ZIP")
root = min(roots, key=lambda p: p.count(os.sep))
proj = os.path.join("work", "project")
shutil.move(root, proj)
print("project root:", root)

# ---- find the app module ----
app_file = None
cands = []
for dp, dn, fn in os.walk(proj):
    for f in fn:
        if f in ("build.gradle", "build.gradle.kts"):
            cands.append(os.path.join(dp, f))
cands.sort(key=lambda p: p.count(os.sep))
for c in cands:
    if "com.android.application" in open(c, encoding="utf-8", errors="ignore").read():
        app_file = c
        break
if not app_file:
    sys.exit("no com.android.application module found")
app_dir = os.path.dirname(app_file)
print("app module:", app_dir)

# ---- patch applicationId / versionCode / versionName ----
text = open(app_file, encoding="utf-8").read()

def set_or_insert(text, key, value_literal, pattern):
    new, n = re.subn(pattern, lambda m: m.group(1) + value_literal, text, count=1)
    if n:
        return new
    m = re.search(r"defaultConfig\s*\{", text)
    if not m:
        print("WARNING: defaultConfig not found, cannot set", key)
        return text
    return text[: m.end()] + "\n        %s = %s" % (key, value_literal) + text[m.end():]

text = set_or_insert(text, "applicationId", json.dumps(pkg), r"(applicationId\s*=?\s*)[\"'][^\"']*[\"']")
text = set_or_insert(text, "versionCode", str(vcode), r"(versionCode\s*=?\s*)\d+")
text = set_or_insert(text, "versionName", json.dumps(vname, ensure_ascii=False), r"(versionName\s*=?\s*)[\"'][^\"']*[\"']")
open(app_file, "w", encoding="utf-8").write(text)

# ---- app label ----
def xml_escape(s):
    return (s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
             .replace("'", "\\'").replace('"', '\\"'))

patched_label = False
strings = os.path.join(app_dir, "src", "main", "res", "values", "strings.xml")
if os.path.exists(strings):
    s = open(strings, encoding="utf-8").read()
    s2, n = re.subn(r'(<string\s+name="app_name"[^>]*>)(.*?)(</string>)',
                    lambda m: m.group(1) + xml_escape(name) + m.group(3), s, count=1, flags=re.S)
    if n:
        open(strings, "w", encoding="utf-8").write(s2)
        patched_label = True
manifest = os.path.join(app_dir, "src", "main", "AndroidManifest.xml")
if os.path.exists(manifest):
    m = open(manifest, encoding="utf-8").read()
    m2, n = re.subn(r'(<application[^>]*?android:label=")([^"@][^"]*)(")',
                    lambda x: x.group(1) + html.escape(name, quote=True) + x.group(3), m, count=1, flags=re.S)
    if n:
        open(manifest, "w", encoding="utf-8").write(m2)
        patched_label = True
print("label patched:", patched_label)

# ---- icon ----
if params.get("hasIcon"):
    try:
        from PIL import Image
    except ImportError:
        subprocess.run([sys.executable, "-m", "pip", "install", "--quiet", "pillow"], check=True)
        from PIL import Image
    res = os.path.join(app_dir, "src", "main", "res")
    for f in glob.glob(os.path.join(res, "mipmap-*", "ic_launcher*")):
        os.remove(f)
    img = Image.open(os.path.join(job, "icon.png")).convert("RGBA")
    for dens, size in {"mdpi": 48, "hdpi": 72, "xhdpi": 96, "xxhdpi": 144, "xxxhdpi": 192}.items():
        d = os.path.join(res, "mipmap-" + dens)
        os.makedirs(d, exist_ok=True)
        icon = img.resize((size, size), Image.LANCZOS)
        icon.save(os.path.join(d, "ic_launcher.png"))
        icon.save(os.path.join(d, "ic_launcher_round.png"))
    mt = open(manifest, encoding="utf-8").read() if os.path.exists(manifest) else ""
    if "@mipmap/ic_launcher" not in mt:
        print("WARNING: manifest does not use @mipmap/ic_launcher; icon may not be applied")
print("prepare done")
