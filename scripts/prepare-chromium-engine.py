#!/usr/bin/env python3
"""
Prepares prebuilt Chromium ContentShell (Android arm64-v8a) engine artifacts for Gradle:
  - app/build/chromium-engine/jniLibs/arm64-v8a/{libcontent_shell_content_view.so,libchrome_crashpad_handler.so}
  - app/build/chromium-engine/assets/{content_shell.pak,icudtl.dat,snapshot_blob_64.bin}
  - app/build/chromium-engine/res/ (Chromium-only resources, excluding AndroidX/Material duplicates)
  - app/build/chromium-engine/chromium-api-stubs.jar (compileOnly + unit-test stubs)
  - .chromium-cache/dex-<rev>/classes*.dex (for lossless D8 DEX merging)
"""

import glob
import os
import re
import shutil
import struct
import subprocess
import sys
import urllib.request
import xml.etree.ElementTree as ET
import zipfile
import zlib

ROOT_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
PROPS_FILE = os.path.join(ROOT_DIR, "chromium-engine.properties")
CACHE_DIR = os.path.join(ROOT_DIR, ".chromium-cache")
OUT_DIR = os.path.join(ROOT_DIR, "app", "build", "chromium-engine")
STAMP_FILE = os.path.join(OUT_DIR, ".stamp")

SCRATCH_APK_CANDIDATE = (
    "/Users/isamax/.gemini/antigravity/brain/"
    "979ba840-2352-426f-bfd8-a5d5a1eb256b/scratch/ContentShell-{rev}.apk"
)

ANDROID_NS = "http://schemas.android.com/apk/res/android"
TOOLS_NS = "http://schemas.android.com/tools"
ET.register_namespace("android", ANDROID_NS)
ET.register_namespace("tools", TOOLS_NS)

# Prefixes of resources already supplied by Gradle's androidx.appcompat:1.7.0 / androidx.core:1.17.0
# or app/src/main/res/ — never duplicate these into chromium-engine/res.
SKIP_RESOURCE_PREFIXES = (
    "abc_",
    "mtrl_",
    "m3_",
    "design_",
    "material_",
    "compat_",
    "notification_",
    "status_bar_notification_",
    "androidx_",
    "common_google_",
    "Base.Theme.AppCompat",
    "Base.V",
    "Base.Widget.AppCompat",
    "Platform.AppCompat",
    "Platform.V",
    "Platform.Widget.AppCompat",
    "RtlOverlay.",
    "TextAppearance.AppCompat",
    "TextAppearance.Compat",
    "Theme.AppCompat",
    "ThemeOverlay.AppCompat",
    "Widget.AppCompat",
    "Widget.Compat",
    "Widget.Support",
    "AlertDialog.AppCompat",
    "Animation.AppCompat",
)

SKIP_EXACT_NAMES = {
    ("string", "app_name"),
    ("string", "setup_title"),
    ("string", "settings_title"),
    ("color", "window_bg"),
    ("style", "Theme.ZulipWeb"),
    ("style", "Theme.ZulipWeb.Settings"),
    ("styleable", "AppCompatTheme"),
    ("styleable", "AppCompatTextView"),
    ("styleable", "AppCompatImageView"),
    ("styleable", "AppCompatSeekBar"),
    ("styleable", "ActionBar"),
    ("styleable", "ActionBarLayout"),
    ("styleable", "ActionMenuItemView"),
    ("styleable", "ActionMenuView"),
    ("styleable", "ActionMode"),
    ("styleable", "ActivityChooserView"),
    ("styleable", "AlertDialog"),
    ("styleable", "DrawerArrowToggle"),
    ("styleable", "LinearLayoutCompat"),
    ("styleable", "ListPopupWindow"),
    ("styleable", "MenuGroup"),
    ("styleable", "MenuItem"),
    ("styleable", "MenuView"),
    ("styleable", "PopupWindow"),
    ("styleable", "PopupWindowBackgroundState"),
    ("styleable", "SearchView"),
    ("styleable", "Spinner"),
    ("styleable", "SwitchCompat"),
    ("styleable", "TextAppearance"),
    ("styleable", "Toolbar"),
    ("styleable", "View"),
    ("styleable", "ViewBackgroundHelper"),
    ("styleable", "ViewStubCompat"),
    ("styleable", "FontFamily"),
    ("styleable", "FontFamilyFont"),
    ("styleable", "GradientColor"),
    ("styleable", "GradientColorItem"),
    ("styleable", "ColorStateListItem"),
    ("styleable", "Capability"),
    ("styleable", "Shortcut"),
    ("styleable", "RecyclerView"),
    ("attr", "alpha"),
    ("attr", "font"),
    ("attr", "fontProviderAuthority"),
    ("attr", "fontProviderCerts"),
    ("attr", "fontProviderFetchStrategy"),
    ("attr", "fontProviderFetchTimeout"),
    ("attr", "fontProviderPackage"),
    ("attr", "fontProviderQuery"),
    ("attr", "fontProviderSystemFontFamily"),
    ("attr", "fontStyle"),
    ("attr", "fontVariationSettings"),
    ("attr", "fontWeight"),
    ("attr", "ttcIndex"),
    ("attr", "lStar"),
    ("attr", "nestedScrollViewStyle"),
    ("attr", "queryPatterns"),
    ("attr", "shortcutMatchRequired"),
    ("attr", "listChoiceBackgroundIndicator"),
    ("attr", "colorPrimary"),
    ("attr", "colorPrimaryDark"),
    ("attr", "colorAccent"),
    ("attr", "colorControlNormal"),
    ("attr", "colorControlActivated"),
    ("attr", "colorControlHighlight"),
    ("attr", "selectableItemBackground"),
    ("attr", "selectableItemBackgroundBorderless"),
    ("attr", "dividerHorizontal"),
    ("attr", "dividerVertical"),
    ("attr", "actionBarSize"),
    ("attr", "textColorAlertDialogListItem"),
    ("attr", "buttonBarStyle"),
    ("attr", "buttonBarButtonStyle"),
    ("attr", "dialogPreferredPadding"),
    ("attr", "listPreferredItemPaddingLeft"),
    ("attr", "listPreferredItemPaddingRight"),
    ("attr", "listPreferredItemHeightSmall"),
}


def read_properties(path):
    props = {}
    with open(path, "r", encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if not line or line.startswith("#") or "=" not in line:
                continue
            k, v = line.split("=", 1)
            props[k.strip()] = v.strip()
    return props


def resolve_android_home():
    for candidate in (
        os.environ.get("ANDROID_HOME"),
        os.environ.get("ANDROID_SDK_ROOT"),
        "/opt/homebrew/share/android-commandlinetools",
        os.path.expanduser("~/Library/Android/sdk"),
    ):
        if candidate and os.path.isdir(candidate):
            return candidate
    raise RuntimeError("ANDROID_HOME not found")


def resolve_java_home():
    for candidate in (
        os.environ.get("JAVA_HOME"),
        "/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home",
    ):
        if candidate and os.path.isfile(os.path.join(candidate, "bin", "javac")):
            return candidate
    raise RuntimeError("JAVA_HOME with javac not found")


def latest_build_tools(android_home):
    bt_dir = os.path.join(android_home, "build-tools")
    versions = sorted(os.listdir(bt_dir), key=lambda s: [int(x) if x.isdigit() else x for x in re.split(r"(\d+)", s)])
    return os.path.join(bt_dir, versions[-1])


def download_content_shell_apk(rev, dest_apk):
    scratch_apk = SCRATCH_APK_CANDIDATE.format(rev=rev)
    if os.path.isfile(scratch_apk) and os.path.getsize(scratch_apk) > 50_000_000:
        print(f"[chromium] Copying pre-fetched ContentShell-{rev}.apk from scratch...")
        shutil.copy2(scratch_apk, dest_apk)
        return

    url = f"https://commondatastorage.googleapis.com/chromium-browser-snapshots/Android_Arm64/{rev}/chrome-android.zip"
    print(f"[chromium] Streaming ContentShell.apk from {url} ...")
    req = urllib.request.Request(url, headers={"Range": "bytes=-65536"})
    tail = urllib.request.urlopen(req).read()
    idx = tail.rfind(b"PK\x05\x06")
    cd_size, cd_offset = struct.unpack_from("<II", tail, idx + 12)
    req2 = urllib.request.Request(url, headers={"Range": f"bytes={cd_offset}-{cd_offset + cd_size - 1}"})
    cd = urllib.request.urlopen(req2).read()

    pos = 0
    while pos < len(cd) and cd[pos : pos + 4] == b"PK\x01\x02":
        comp_sz, _uncomp_sz, fn_len, ex_len, cm_len = struct.unpack_from("<IIHHH", cd, pos + 20)
        lh_off = struct.unpack_from("<I", cd, pos + 42)[0]
        name = cd[pos + 46 : pos + 46 + fn_len].decode("utf-8", "replace")
        if name.endswith("ContentShell.apk"):
            req_lh = urllib.request.Request(url, headers={"Range": f"bytes={lh_off}-{lh_off + 128}"})
            lh = urllib.request.urlopen(req_lh).read()
            l_fn_len, l_ex_len = struct.unpack_from("<HH", lh, 26)
            data_start = lh_off + 30 + l_fn_len + l_ex_len
            data_end = data_start + comp_sz - 1
            req_body = urllib.request.Request(url, headers={"Range": f"bytes={data_start}-{data_end}"})
            d = zlib.decompressobj(-zlib.MAX_WBITS)
            tmp_apk = dest_apk + ".tmp"
            with urllib.request.urlopen(req_body) as resp, open(tmp_apk, "wb") as out:
                while True:
                    chunk = resp.read(1024 * 1024)
                    if not chunk:
                        break
                    out.write(d.decompress(chunk))
                out.write(d.flush())
            os.replace(tmp_apk, dest_apk)
            print(f"[chromium] Saved {dest_apk} ({os.path.getsize(dest_apk)} bytes)")
            return
        pos += 46 + fn_len + ex_len + cm_len
    raise RuntimeError(f"ContentShell.apk not found inside {url}")


def ensure_apktool(version):
    jar_path = os.path.join(CACHE_DIR, f"apktool-cli-{version}.jar")
    if os.path.isfile(jar_path) and os.path.getsize(jar_path) > 10_000_000:
        return jar_path
    url = f"https://repo1.maven.org/maven2/org/apktool/apktool-cli/{version}/apktool-cli-{version}.jar"
    print(f"[chromium] Downloading apktool-cli {version} ...")
    tmp = jar_path + ".tmp"
    urllib.request.urlretrieve(url, tmp)
    os.replace(tmp, jar_path)
    return jar_path


def extract_native_and_assets(apk_path, dex_dir):
    jni_dir = os.path.join(OUT_DIR, "jniLibs", "arm64-v8a")
    assets_dir = os.path.join(OUT_DIR, "assets")
    os.makedirs(jni_dir, exist_ok=True)
    os.makedirs(assets_dir, exist_ok=True)
    os.makedirs(dex_dir, exist_ok=True)

    wanted_jni = {
        "lib/arm64-v8a/libcontent_shell_content_view.so",
        "lib/arm64-v8a/libchrome_crashpad_handler.so",
    }
    wanted_assets = {
        "assets/content_shell.pak",
        "assets/icudtl.dat",
        "assets/snapshot_blob_64.bin",
    }

    with zipfile.ZipFile(apk_path, "r") as zf:
        for info in zf.infolist():
            if info.filename in wanted_jni:
                dst = os.path.join(jni_dir, os.path.basename(info.filename))
                with zf.open(info) as src, open(dst, "wb") as out:
                    shutil.copyfileobj(src, out, length=4 * 1024 * 1024)
            elif info.filename in wanted_assets:
                dst = os.path.join(assets_dir, os.path.basename(info.filename))
                with zf.open(info) as src, open(dst, "wb") as out:
                    shutil.copyfileobj(src, out, length=4 * 1024 * 1024)
            elif re.fullmatch(r"classes\d*\.dex", info.filename):
                dst = os.path.join(dex_dir, info.filename)
                with zf.open(info) as src, open(dst, "wb") as out:
                    shutil.copyfileobj(src, out, length=4 * 1024 * 1024)


def is_skipped_res(rtype, name):
    if (rtype, name) in SKIP_EXACT_NAMES:
        return True
    for pref in SKIP_RESOURCE_PREFIXES:
        if name.startswith(pref):
            return True
    return False


def collect_chromium_res_seeds(dexdump, dex_dir):
    seeds = set()
    for d in sorted(glob.glob(os.path.join(dex_dir, "classes*.dex"))):
        out = subprocess.check_output([dexdump, "-d", d], text=True, errors="replace")
        for block in out.split("Class #"):
            m_cls = re.search(r"Class descriptor  : 'L([^']+);'", block)
            if not m_cls or not m_cls.group(1).startswith("org/chromium/"):
                continue
            for m in re.finditer(r"sget(?:-object)? [v0-9]+, L[^;]+/R\$([a-z]+);\.([A-Za-z0-9_]+):", block):
                rtype, fname = m.group(1), m.group(2)
                if rtype == "styleable":
                    # Styleable fields may be "StyleableName_attrName" or "StyleableName"
                    seeds.add((rtype, fname))
                    if "_" in fname:
                        seeds.add((rtype, fname.split("_", 1)[0]))
                else:
                    seeds.add((rtype, fname))
    # Always ensure core shell_view layout and IDs are included
    seeds.add(("layout", "shell_view"))
    seeds.add(("layout", "content_shell_activity"))
    seeds.add(("id", "toolbar"))
    seeds.add(("id", "contentview_holder"))
    seeds.add(("id", "shell_container"))
    return seeds


REF_RE = re.compile(r"(?:@|\?)(?:\+?)(?:org\.chromium\.content_shell_apk:)?([a-z]+)/([A-Za-z0-9_.]+)")
SHORT_ATTR_RE = re.compile(r"\?(?:org\.chromium\.content_shell_apk:)?([A-Za-z0-9_]+)\b")


def extract_chromium_resources(java_bin, apktool_jar, apk_path, rev, dexdump, dex_dir):
    decoded_dir = os.path.join(CACHE_DIR, f"decoded-{rev}")
    if not os.path.isdir(os.path.join(decoded_dir, "res")):
        print(f"[chromium] Decoding resources with apktool ...")
        subprocess.check_call(
            [java_bin, "-Xmx2g", "-jar", apktool_jar, "d", "-s", "-f", apk_path, "-o", decoded_dir],
            stdout=subprocess.DEVNULL,
        )

    decoded_res = os.path.join(decoded_dir, "res")
    out_res = os.path.join(OUT_DIR, "res")
    if os.path.isdir(out_res):
        shutil.rmtree(out_res)
    os.makedirs(out_res, exist_ok=True)

    # Index all file-based resources: (rtype, name) -> list of (subdir, filename)
    file_index = {}
    for entry in os.listdir(decoded_res):
        sub_path = os.path.join(decoded_res, entry)
        if not os.path.isdir(sub_path) or entry.startswith("values"):
            continue
        rtype = entry.split("-", 1)[0]
        for fn in os.listdir(sub_path):
            base = fn.split(".", 1)[0]
            file_index.setdefault((rtype, base), []).append((entry, fn))

    # Index all values/*.xml entries: (rtype, name) -> list of (subdir, elem)
    tag_to_rtype = {
        "attr": "attr",
        "declare-styleable": "styleable",
        "color": "color",
        "dimen": "dimen",
        "string": "string",
        "style": "style",
        "integer": "integer",
        "bool": "bool",
        "array": "array",
        "string-array": "array",
        "integer-array": "array",
        "plurals": "plurals",
        "fraction": "fraction",
        "id": "id",
    }
    values_index = {}
    for entry in sorted(os.listdir(decoded_res)):
        if not entry.startswith("values"):
            continue
        sub_path = os.path.join(decoded_res, entry)
        if not os.path.isdir(sub_path):
            continue
        for fn in sorted(os.listdir(sub_path)):
            if not fn.endswith(".xml") or fn == "public.xml":
                continue
            try:
                tree = ET.parse(os.path.join(sub_path, fn))
            except ET.ParseError:
                continue
            root = tree.getroot()
            for child in root:
                tag = child.tag
                name = child.attrib.get("name")
                if not name:
                    continue
                if tag == "item":
                    rtype = child.attrib.get("type", "")
                else:
                    rtype = tag_to_rtype.get(tag, "")
                if not rtype:
                    continue
                values_index.setdefault((rtype, name), []).append((entry, child))

    # Transitive closure starting from DEX seeds
    needed = set()
    queue = list(collect_chromium_res_seeds(dexdump, dex_dir))
    while queue:
        item = queue.pop()
        rtype, name = item
        if item in needed or is_skipped_res(rtype, name):
            continue
        needed.add(item)

        # Scan file-based resources
        for subdir, fn in file_index.get(item, ()):
            fpath = os.path.join(decoded_res, subdir, fn)
            if fn.endswith(".xml"):
                text = open(fpath, "r", encoding="utf-8", errors="ignore").read()
                for m in REF_RE.finditer(text):
                    ref_type, ref_name = m.group(1), m.group(2)
                    if ref_type != "android" and not ref_name.startswith("android:"):
                        queue.append((ref_type, ref_name))
                for m in SHORT_ATTR_RE.finditer(text):
                    aname = m.group(1)
                    if aname not in ("android", "attr", "style", "color", "dimen"):
                        queue.append(("attr", aname))

        # Scan values-based resources
        for _subdir, elem in values_index.get(item, ()):
            xml_str = ET.tostring(elem, encoding="unicode")
            for m in REF_RE.finditer(xml_str):
                ref_type, ref_name = m.group(1), m.group(2)
                if ref_type != "android" and not ref_name.startswith("android:"):
                    queue.append((ref_type, ref_name))
            for m in SHORT_ATTR_RE.finditer(xml_str):
                aname = m.group(1)
                if aname not in ("android", "attr", "style", "color", "dimen"):
                    queue.append(("attr", aname))
            # Style <item name="foo"> references attr/foo when not android:*
            if rtype == "style":
                for child in elem:
                    cname = child.attrib.get("name", "")
                    if cname and not cname.startswith("android:"):
                        queue.append(("attr", cname))
            # Also parent of <style parent="...">
            parent = elem.attrib.get("parent", "")
            if parent and not parent.startswith("android:") and not parent.startswith("@android:"):
                p_clean = parent.replace("@style/", "").replace("style/", "")
                queue.append(("style", p_clean))
            # Also dot-notation implicit parent of <style name="Foo.Bar">
            if rtype == "style" and "." in name:
                queue.append(("style", name.rsplit(".", 1)[0]))

    # Write kept file-based resources
    copied_files = 0
    for item in sorted(needed):
        for subdir, fn in file_index.get(item, ()):
            src = os.path.join(decoded_res, subdir, fn)
            dst_dir = os.path.join(out_res, subdir)
            os.makedirs(dst_dir, exist_ok=True)
            out_fn = fn
            if "." not in out_fn:
                head = open(src, "rb").read(16)
                if head.startswith(b"RIFF") and b"WEBP" in head:
                    out_fn = fn + ".webp"
                elif head.startswith(b"\x89PNG"):
                    out_fn = fn + ".png"
                elif head.startswith(b"\xff\xd8"):
                    out_fn = fn + ".jpg"
                elif head.lstrip().startswith(b"<"):
                    out_fn = fn + ".xml"
            dst = os.path.join(dst_dir, out_fn)
            if out_fn.endswith(".xml"):
                text = open(src, "r", encoding="utf-8", errors="ignore").read()
                # Strip apktool's explicit package prefix if any
                text = text.replace("@org.chromium.content_shell_apk:", "@")
                text = text.replace("?org.chromium.content_shell_apk:", "?")
                with open(dst, "w", encoding="utf-8") as f:
                    f.write(text)
            else:
                shutil.copy2(src, dst)
            copied_files += 1

    # Write kept values-based resources grouped by values* folder
    by_subdir = {}
    for item in sorted(needed):
        rtype, name = item
        for subdir, elem in values_index.get(item, ()):
            # Skip duplicate styleable attributes that belong to skipped attrs
            by_subdir.setdefault(subdir, []).append((rtype, name, elem))

    values_count = 0
    for subdir, entries in sorted(by_subdir.items()):
        dst_dir = os.path.join(out_res, subdir)
        os.makedirs(dst_dir, exist_ok=True)
        root_el = ET.Element("resources")
        seen_in_subdir = set()
        for rtype, name, elem in entries:
            key = (rtype, name)
            if key in seen_in_subdir:
                continue
            seen_in_subdir.add(key)
            # Clean apktool package prefixes inside element text/attribs
            raw = ET.tostring(elem, encoding="unicode")
            raw = raw.replace("@org.chromium.content_shell_apk:", "@")
            raw = raw.replace("?org.chromium.content_shell_apk:", "?")
            cleaned = ET.fromstring(raw)
            root_el.append(cleaned)
            values_count += 1
        out_xml = os.path.join(dst_dir, "chromium_values.xml")
        ET.ElementTree(root_el).write(out_xml, encoding="utf-8", xml_declaration=True)

    print(f"[chromium] Extracted {copied_files} resource files and {values_count} value entries into {out_res}")


STUB_SOURCES = {
    "org/chromium/base/ContextUtils.java": """
package org.chromium.base;
import android.content.Context;
public class ContextUtils {
    public static void initApplicationContext(Context appContext) {}
    public static Context getApplicationContext() { return null; }
    public static String getProcessName() { return ""; }
}
""",
    "org/chromium/base/PathUtils.java": """
package org.chromium.base;
public class PathUtils {
    public static void setPrivateDataDirectorySuffix(String suffix) {}
    public static String getDataDirectory() { return ""; }
}
""",
    "org/chromium/base/ApplicationStatus.java": """
package org.chromium.base;
import android.app.Application;
public class ApplicationStatus {
    public static void initialize(Application application) {}
}
""",
    "org/chromium/base/CommandLine.java": """
package org.chromium.base;
public abstract class CommandLine {
    public static boolean isInitialized() { return false; }
    public static void init(String[] args) {}
    public static CommandLine getInstance() { return null; }
    public abstract void appendSwitch(String switchString);
    public abstract void appendSwitchWithValue(String switchString, String value);
    public abstract void removeSwitch(String switchString);
    public abstract boolean hasSwitch(String switchString);
}
""",
    "org/chromium/base/library_loader/LibraryLoader.java": """
package org.chromium.base.library_loader;
public class LibraryLoader {
    public static LibraryLoader getInstance() { return null; }
    public void setLibraryProcessType(int type) {}
    public void ensureInitialized() {}
}
""",
    "org/chromium/net/NetworkChangeNotifier.java": """
package org.chromium.net;
public class NetworkChangeNotifier {
    public static NetworkChangeNotifier init() { return null; }
    public static void setAutoDetectConnectivityState(boolean shouldAutoDetect) {}
}
""",
    "org/chromium/url/GURL.java": """
package org.chromium.url;
public class GURL {
    public GURL(String uri) {}
    public String getSpec() { return ""; }
    public String getValidSpecOrEmpty() { return ""; }
    public String getHost() { return ""; }
    public String getScheme() { return ""; }
    public boolean isEmpty() { return true; }
    public boolean isValid() { return false; }
}
""",
    "org/chromium/ui/insets/InsetObserver.java": """
package org.chromium.ui.insets;
public class InsetObserver {}
""",
    "org/chromium/ui/base/WindowAndroid.java": """
package org.chromium.ui.base;
import android.content.Intent;
import android.view.View;
public class WindowAndroid {
    public interface IntentCallback {
        void onIntentCompleted(int resultCode, Intent data);
    }
    public void setAnimationPlaceholderView(View view) {}
    public void destroy() {}
}
""",
    "org/chromium/ui/base/IntentRequestTracker.java": """
package org.chromium.ui.base;
import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
public interface IntentRequestTracker {
    static IntentRequestTracker createFromActivity(Activity activity) { return null; }
    boolean onActivityResult(int requestCode, int resultCode, Intent data);
    void restoreInstanceState(Bundle bundle);
    void saveInstanceState(Bundle bundle);
}
""",
    "org/chromium/ui/base/ActivityWindowAndroid.java": """
package org.chromium.ui.base;
import android.content.Context;
import org.chromium.ui.insets.InsetObserver;
public class ActivityWindowAndroid extends WindowAndroid {
    public ActivityWindowAndroid(
        Context context,
        boolean listenToActivityState,
        IntentRequestTracker intentRequestTracker,
        InsetObserver insetObserver,
        boolean trackOcclusion
    ) {}
}
""",
    "org/chromium/components/embedder_support/view/ContentViewRenderView.java": """
package org.chromium.components.embedder_support.view;
import android.content.Context;
import android.view.SurfaceView;
import android.widget.FrameLayout;
import org.chromium.content_public.browser.WebContents;
public class ContentViewRenderView extends FrameLayout {
    public ContentViewRenderView(Context context) { super(context); }
    public SurfaceView getSurfaceView() { return null; }
    public void setSurfaceViewBackgroundColor(int color) {}
    public void setCurrentWebContents(WebContents webContents) {}
}
""",
    "org/chromium/content_public/browser/DeviceUtils.java": """
package org.chromium.content_public.browser;
import android.content.Context;
public class DeviceUtils {
    public static void updateDeviceSpecificUserAgentSwitch(Context context) {}
}
""",
    "org/chromium/content_public/browser/BrowserStartupController.java": """
package org.chromium.content_public.browser;
public interface BrowserStartupController {
    interface StartupMetrics {}
    interface StartupCallback {
        void onSuccess(StartupMetrics metrics);
        void onFailure();
    }
    static BrowserStartupController getInstance() { return null; }
    boolean isFullBrowserStarted();
    boolean isNativeStarted();
    void startBrowserProcessesAsync(
        int libraryProcessType,
        boolean startGpuProcess,
        boolean startMinimalBrowser,
        boolean allocateChildConnection,
        StartupCallback callback
    );
}
""",
    "org/chromium/content_public/browser/LoadUrlParams.java": """
package org.chromium.content_public.browser;
public class LoadUrlParams {
    public LoadUrlParams(String url) {}
    public void setShouldReplaceCurrentEntry(boolean shouldReplaceCurrentEntry) {}
}
""",
    "org/chromium/content_public/browser/NavigationResult.java": """
package org.chromium.content_public.browser;
public class NavigationResult {}
""",
    "org/chromium/content_public/browser/NavigationController.java": """
package org.chromium.content_public.browser;
public interface NavigationController {
    boolean canGoBack();
    void goBack();
    void reload(boolean checkForRepost);
    void reloadBypassingCache(boolean checkForRepost);
    NavigationResult loadUrl(LoadUrlParams params);
    void clearHistory();
}
""",
    "org/chromium/content_public/browser/JavaScriptCallback.java": """
package org.chromium.content_public.browser;
public interface JavaScriptCallback {
    void handleJavaScriptResult(String jsonResult);
}
""",
    "org/chromium/content_public/browser/JavascriptInjector.java": """
package org.chromium.content_public.browser;
import java.lang.annotation.Annotation;
public interface JavascriptInjector {
    static JavascriptInjector fromWebContents(WebContents webContents) { return null; }
    void addPossiblyUnsafeInterface(Object object, String name, Class<? extends Annotation> requiredAnnotation);
    void removeInterface(String name);
}
""",
    "org/chromium/content_public/browser/NavigationHandle.java": """
package org.chromium.content_public.browser;
import org.chromium.url.GURL;
public class NavigationHandle {
    public GURL getUrl() { return null; }
    public boolean isInPrimaryMainFrame() { return false; }
    public boolean isRedirect() { return false; }
    public boolean isSameDocument() { return false; }
    public boolean isErrorPage() { return false; }
    public boolean isDownload() { return false; }
    public boolean hasCommitted() { return false; }
    public int errorCode() { return 0; }
    public int httpStatusCode() { return 0; }
}
""",
    "org/chromium/content_public/browser/Page.java": """
package org.chromium.content_public.browser;
public class Page {}
""",
    "org/chromium/content_public/browser/GlobalRenderFrameHostId.java": """
package org.chromium.content_public.browser;
public final class GlobalRenderFrameHostId {}
""",
    "org/chromium/content_public/browser/LoadCommittedDetails.java": """
package org.chromium.content_public.browser;
public class LoadCommittedDetails {}
""",
    "org/chromium/content_public/browser/WebContents.java": """
package org.chromium.content_public.browser;
import org.chromium.url.GURL;
public interface WebContents {
    NavigationController getNavigationController();
    void evaluateJavaScript(String script, JavaScriptCallback callback);
    void evaluateJavaScriptForTests(String script, JavaScriptCallback callback);
    GURL getLastCommittedUrl();
    GURL getVisibleUrl();
    float getLoadProgress();
    boolean isLoading();
    boolean isDestroyed();
    void stop();
    void updateWebContentsVisibility(int visibility);
}
""",
    "org/chromium/content_public/browser/WebContentsObserver.java": """
package org.chromium.content_public.browser;
import org.chromium.url.GURL;
public abstract class WebContentsObserver {
    protected WebContentsObserver() {}
    public WebContentsObserver(WebContents webContents) {}
    public final void observe(WebContents webContents) {}
    public void didStartLoading(GURL url) {}
    public void didStopLoading(GURL url, boolean isKnownValid) {}
    public void loadProgressChanged(float progress) {}
    public void didStartNavigationInPrimaryMainFrame(NavigationHandle navigationHandle) {}
    public void didRedirectNavigation(NavigationHandle navigationHandle) {}
    public void didFinishNavigationInPrimaryMainFrame(NavigationHandle navigationHandle) {}
    public void primaryMainDocumentElementAvailable() {}
    public void documentLoadedInPrimaryMainFrame(Page page, GlobalRenderFrameHostId rfhId, int httpStatusCode) {}
    public void didFinishLoadInPrimaryMainFrame(Page page, GlobalRenderFrameHostId rfhId, GURL url, boolean isKnownValid, int rfhLifecycleState) {}
    public void didFailLoad(boolean isInPrimaryMainFrame, int errorCode, GURL failingUrl, int rfhLifecycleState) {}
    public void primaryMainFrameRenderProcessGone(int terminationStatus) {}
}
""",
    "org/chromium/content_shell/Shell.java": """
package org.chromium.content_shell;
import android.content.Context;
import android.util.AttributeSet;
import android.view.View;
import android.widget.LinearLayout;
import org.chromium.content_public.browser.WebContents;
public class Shell extends LinearLayout {
    public Shell(Context context, AttributeSet attrs) { super(context, attrs); }
    public WebContents getWebContents() { return null; }
    public View getContentView() { return null; }
    public boolean isDestroyed() { return false; }
    public boolean isLoading() { return false; }
    public void loadUrl(String url) {}
    public void close() {}
}
""",
    "org/chromium/content_shell/ShellManager.java": """
package org.chromium.content_shell;
import android.content.Context;
import android.util.AttributeSet;
import android.widget.FrameLayout;
import org.chromium.components.embedder_support.view.ContentViewRenderView;
import org.chromium.ui.base.WindowAndroid;
public class ShellManager extends FrameLayout {
    public ShellManager(Context context, AttributeSet attrs) { super(context, attrs); }
    public void setWindow(WindowAndroid window) {}
    public ContentViewRenderView getContentViewRenderView() { return null; }
    public Shell getActiveShell() { return null; }
    public void launchShell(String url) {}
    public void destroy() {}
}
""",
}


def build_stubs_jar(java_home, android_home):
    src_dir = os.path.join(OUT_DIR, "stub-src")
    cls_dir = os.path.join(OUT_DIR, "stub-classes")
    if os.path.isdir(src_dir):
        shutil.rmtree(src_dir)
    if os.path.isdir(cls_dir):
        shutil.rmtree(cls_dir)
    os.makedirs(src_dir, exist_ok=True)
    os.makedirs(cls_dir, exist_ok=True)

    java_files = []
    for rel_path, content in STUB_SOURCES.items():
        full = os.path.join(src_dir, rel_path)
        os.makedirs(os.path.dirname(full), exist_ok=True)
        with open(full, "w", encoding="utf-8") as f:
            f.write(content.lstrip())
        java_files.append(full)

    android_jar = os.path.join(android_home, "platforms", "android-36", "android.jar")
    javac_bin = os.path.join(java_home, "bin", "javac")
    jar_bin = os.path.join(java_home, "bin", "jar")

    subprocess.check_call(
        [javac_bin, "--release", "17", "-cp", android_jar, "-d", cls_dir] + java_files
    )
    out_jar = os.path.join(OUT_DIR, "chromium-api-stubs.jar")
    subprocess.check_call([jar_bin, "cf", out_jar, "-C", cls_dir, "."])
    print(f"[chromium] Built {out_jar}")


def main():
    props = read_properties(PROPS_FILE)
    rev = props["chromiumSnapshotRevision"]
    apktool_ver = props.get("apktoolVersion", "2.11.1")
    stamp_val = f"rev={rev};apktool={apktool_ver};v=5"

    dex_dir = os.path.join(CACHE_DIR, f"dex-{rev}")
    if (
        os.path.isfile(STAMP_FILE)
        and open(STAMP_FILE, "r", encoding="utf-8").read().strip() == stamp_val
        and os.path.isfile(os.path.join(OUT_DIR, "chromium-api-stubs.jar"))
        and os.path.isfile(os.path.join(OUT_DIR, "jniLibs", "arm64-v8a", "libcontent_shell_content_view.so"))
        and os.path.isdir(dex_dir)
    ):
        print(f"[chromium] Up-to-date ({stamp_val})")
        return

    os.makedirs(CACHE_DIR, exist_ok=True)
    os.makedirs(OUT_DIR, exist_ok=True)

    android_home = resolve_android_home()
    java_home = resolve_java_home()
    bt_dir = latest_build_tools(android_home)
    dexdump = os.path.join(bt_dir, "dexdump")
    java_bin = os.path.join(java_home, "bin", "java")

    apk_path = os.path.join(CACHE_DIR, f"ContentShell-{rev}.apk")
    if not os.path.isfile(apk_path) or os.path.getsize(apk_path) < 50_000_000:
        download_content_shell_apk(rev, apk_path)

    extract_native_and_assets(apk_path, dex_dir)
    apktool_jar = ensure_apktool(apktool_ver)
    extract_chromium_resources(java_bin, apktool_jar, apk_path, rev, dexdump, dex_dir)
    build_stubs_jar(java_home, android_home)

    with open(STAMP_FILE, "w", encoding="utf-8") as f:
        f.write(stamp_val + "\n")
    print(f"[chromium] Preparation complete ({stamp_val})")


if __name__ == "__main__":
    main()
