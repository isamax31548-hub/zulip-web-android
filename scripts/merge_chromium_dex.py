#!/usr/bin/env python3
"""
Merges prebuilt Chromium ContentShell DEX classes into a Gradle-built APK using Google's official
d8.jar (DexFilePerClassFileConsumer -> DexIndexedConsumer), then zipaligns and re-signs the APK.

Usage:
  python3 scripts/merge_chromium_dex.py \
      --apk app/build/outputs/apk/release/app-release.apk \
      --variant release
"""

import argparse
import glob
import os
import re
import shutil
import subprocess
import sys
import tempfile
import zipfile

ROOT_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
PROPS_FILE = os.path.join(ROOT_DIR, "chromium-engine.properties")
CACHE_DIR = os.path.join(ROOT_DIR, ".chromium-cache")

MERGER_JAVA = r"""
import com.android.tools.r8.*;
import com.android.tools.r8.origin.Origin;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

public class ChromiumDexMerger {
    private static final String[] EXCLUDED_PREFIXES = new String[] {
        "Lnet/bytebuddy/",
        "Lorg/mockito/",
        "Lorg/junit/",
        "Lorg/hamcrest/",
        "Landroidx/test/",
        "Lcom/google/android/apps/common/testing/",
        "Lcom/google/android/gms/",
        "Lorg/chromium/content_shell_apk/Test",
        "Lorg/chromium/content_shell_apk/ChildProcessLauncherTestUtils",
    };

    private static boolean isExcludedChromiumClass(String desc) {
        for (String pref : EXCLUDED_PREFIXES) {
            if (desc.startsWith(pref)) return true;
        }
        return false;
    }

    private static Map<String, byte[]> splitDexFiles(List<Path> dexPaths, boolean filterChromium) throws Exception {
        ConcurrentHashMap<String, byte[]> map = new ConcurrentHashMap<>();
        DexFilePerClassFileConsumer consumer = new DexFilePerClassFileConsumer() {
            @Override
            public void accept(
                String primaryClassDescriptor,
                ByteDataView data,
                Set<String> descriptors,
                DiagnosticsHandler handler
            ) {
                if (filterChromium && isExcludedChromiumClass(primaryClassDescriptor)) {
                    return;
                }
                map.putIfAbsent(primaryClassDescriptor, data.copyByteData());
            }

            @Override
            public void finished(DiagnosticsHandler handler) {}
        };

        D8Command.Builder b = D8Command.builder()
            .setMinApiLevel(29)
            .setProgramConsumer(consumer);
        for (Path p : dexPaths) {
            b.addProgramFiles(p);
        }
        D8.run(b.build());
        return map;
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 3) {
            System.err.println("Usage: ChromiumDexMerger <outZip> <chromiumDexDir> <appDexDir>");
            System.exit(2);
        }
        Path outZip = Paths.get(args[0]);
        Path chromiumDir = Paths.get(args[1]);
        Path appDir = Paths.get(args[2]);

        List<Path> chromiumDex = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(chromiumDir, "classes*.dex")) {
            for (Path p : ds) chromiumDex.add(p);
        }
        Collections.sort(chromiumDex);

        List<Path> appDex = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(appDir, "classes*.dex")) {
            for (Path p : ds) appDex.add(p);
        }
        Collections.sort(appDex);

        System.out.println("[dex-merge] Splitting Chromium DEX (" + chromiumDex.size() + " files)...");
        Map<String, byte[]> chromiumClasses = splitDexFiles(chromiumDex, true);
        System.out.println("[dex-merge] Kept " + chromiumClasses.size() + " Chromium classes");

        System.out.println("[dex-merge] Splitting App DEX (" + appDex.size() + " files)...");
        Map<String, byte[]> appClasses = splitDexFiles(appDex, false);
        System.out.println("[dex-merge] App classes: " + appClasses.size());

        int appAdded = 0;
        int appOverrode = 0;
        Map<String, byte[]> merged = new LinkedHashMap<>(chromiumClasses);
        for (Map.Entry<String, byte[]> e : appClasses.entrySet()) {
            String key = e.getKey();
            boolean isProtectedChromiumClass =
                (key.startsWith("Lgen/base_module/") || key.startsWith("Lorg/chromium/"))
                    && !key.equals("Lorg/chromium/build/NativeLibraries;");
            if (isProtectedChromiumClass) {
                continue;
            }
            if (merged.containsKey(key)) {
                appOverrode++;
            } else {
                appAdded++;
            }
            merged.put(key, e.getValue());
        }
        System.out.println(
            "[dex-merge] App classes merged: added=" + appAdded
                + ", overrode=" + appOverrode
                + " (total=" + merged.size() + ")"
        );

        D8Command.Builder mergeBuilder = D8Command.builder()
            .setMinApiLevel(29)
            .setProgramConsumer(new DexIndexedConsumer.ArchiveConsumer(outZip));

        for (Map.Entry<String, byte[]> e : merged.entrySet()) {
            mergeBuilder.addDexProgramData(e.getValue(), Origin.unknown());
        }
        D8.run(mergeBuilder.build());
        System.out.println("[dex-merge] Wrote merged DEX archive: " + outZip + " (" + Files.size(outZip) + " bytes)");
    }
}
"""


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


def ensure_merger_class(java_home, d8_jar):
    tool_dir = os.path.join(CACHE_DIR, "dex-merger-tool")
    os.makedirs(tool_dir, exist_ok=True)
    src = os.path.join(tool_dir, "ChromiumDexMerger.java")
    cls = os.path.join(tool_dir, "ChromiumDexMerger.class")
    if not os.path.isfile(src) or open(src, "r", encoding="utf-8").read() != MERGER_JAVA:
        with open(src, "w", encoding="utf-8") as f:
            f.write(MERGER_JAVA)
        if os.path.isfile(cls):
            os.remove(cls)
    if not os.path.isfile(cls):
        javac_bin = os.path.join(java_home, "bin", "javac")
        subprocess.check_call([javac_bin, "--release", "17", "-cp", d8_jar, src])
    return tool_dir


def resolve_release_signing():
    env_store = os.environ.get("SIGNING_STORE_FILE", "").strip()
    if env_store:
        return (
            env_store,
            os.environ.get("SIGNING_STORE_PASSWORD", ""),
            os.environ.get("SIGNING_KEY_ALIAS", ""),
            os.environ.get("SIGNING_KEY_PASSWORD", ""),
        )
    for cand in (
        os.path.join(ROOT_DIR, "release-keystore.properties"),
        os.path.join(ROOT_DIR, "..", "android", "release-keystore.properties"),
    ):
        if os.path.isfile(cand):
            props = read_properties(cand)
            store_rel = props["storeFile"]
            local_store = os.path.join(ROOT_DIR, store_rel)
            store_file = local_store if os.path.isfile(local_store) else os.path.join(ROOT_DIR, "..", "android", store_rel)
            return (
                os.path.abspath(store_file),
                props["storePassword"],
                props["keyAlias"],
                props["keyPassword"],
            )
    return None


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--apk", required=True)
    parser.add_argument("--variant", required=True, choices=["debug", "release"])
    args = parser.parse_args()

    apk_path = os.path.abspath(args.apk)
    if not os.path.isfile(apk_path):
        raise RuntimeError(f"APK not found: {apk_path}")

    props = read_properties(PROPS_FILE)
    rev = props["chromiumSnapshotRevision"]
    chromium_dex_dir = os.path.join(CACHE_DIR, f"dex-{rev}")
    if not os.path.isdir(chromium_dex_dir):
        raise RuntimeError(f"Chromium DEX directory missing: {chromium_dex_dir}. Run prepare-chromium-engine.py first.")

    android_home = resolve_android_home()
    java_home = resolve_java_home()
    bt_dir = latest_build_tools(android_home)
    d8_jar = os.path.join(bt_dir, "lib", "d8.jar")
    zipalign = os.path.join(bt_dir, "zipalign")
    apksigner = os.path.join(bt_dir, "apksigner")
    java_bin = os.path.join(java_home, "bin", "java")

    # Skip if already merged (idempotency marker inside APK)
    marker_name = f"META-INF/zulip-chromium-{rev}.marker"
    with zipfile.ZipFile(apk_path, "r") as zf:
        if marker_name in zf.namelist():
            print(f"[dex-merge] APK already contains Chromium DEX ({rev}), skipping.")
            return

    tool_dir = ensure_merger_class(java_home, d8_jar)

    with tempfile.TemporaryDirectory() as tmp:
        app_dex_dir = os.path.join(tmp, "app_dex")
        os.makedirs(app_dex_dir, exist_ok=True)
        with zipfile.ZipFile(apk_path, "r") as zf:
            for name in zf.namelist():
                if re.fullmatch(r"classes\d*\.dex", name):
                    with zf.open(name) as src, open(os.path.join(app_dex_dir, name), "wb") as dst:
                        shutil.copyfileobj(src, dst)

        merged_dex_zip = os.path.join(tmp, "merged_dex.zip")
        subprocess.check_call(
            [
                java_bin,
                "-Xmx4g",
                "-cp",
                f"{d8_jar}:{tool_dir}",
                "ChromiumDexMerger",
                merged_dex_zip,
                chromium_dex_dir,
                app_dex_dir,
            ]
        )

        repacked_apk = os.path.join(tmp, "repacked.apk")
        with zipfile.ZipFile(apk_path, "r") as zin, zipfile.ZipFile(repacked_apk, "w") as zout:
            for info in zin.infolist():
                fn = info.filename
                if re.fullmatch(r"classes\d*\.dex", fn):
                    continue
                if fn.startswith("META-INF/") and (
                    fn.endswith(".SF") or fn.endswith(".RSA") or fn.endswith(".DSA") or fn.endswith(".EC") or fn == "META-INF/MANIFEST.MF"
                ):
                    continue
                data = zin.read(fn)
                new_info = zipfile.ZipInfo(fn)
                new_info.compress_type = info.compress_type
                zout.writestr(new_info, data)

            with zipfile.ZipFile(merged_dex_zip, "r") as zdex:
                for info in zdex.infolist():
                    if re.fullmatch(r"classes\d*\.dex", info.filename):
                        zi = zipfile.ZipInfo(info.filename)
                        zi.compress_type = zipfile.ZIP_DEFLATED
                        zout.writestr(zi, zdex.read(info.filename))

            zout.writestr(marker_name, f"chromiumSnapshotRevision={rev}\n")

        aligned_apk = os.path.join(tmp, "aligned.apk")
        subprocess.check_call([zipalign, "-p", "-f", "4", repacked_apk, aligned_apk])

        env = os.environ.copy()
        env["JAVA_HOME"] = java_home
        env["PATH"] = f"{os.path.join(java_home, 'bin')}:{env.get('PATH', '')}"

        if args.variant == "release":
            signing = resolve_release_signing()
            if signing is None:
                shutil.copy2(aligned_apk, apk_path)
                print("[dex-merge] No release keystore found; wrote unsigned aligned APK.")
                return
            store_file, store_pass, key_alias, key_pass = signing
            subprocess.check_call(
                [
                    apksigner,
                    "sign",
                    "--ks",
                    store_file,
                    "--ks-pass",
                    f"pass:{store_pass}",
                    "--ks-key-alias",
                    key_alias,
                    "--key-pass",
                    f"pass:{key_pass}",
                    "--v1-signing-enabled",
                    "true",
                    "--v2-signing-enabled",
                    "true",
                    "--v3-signing-enabled",
                    "true",
                    "--out",
                    apk_path,
                    aligned_apk,
                ],
                env=env,
            )
            subprocess.check_call([apksigner, "verify", "--print-certs", apk_path], env=env)
        else:
            debug_ks = os.path.expanduser("~/.android/debug.keystore")
            if os.path.isfile(debug_ks):
                subprocess.check_call(
                    [
                        apksigner,
                        "sign",
                        "--ks",
                        debug_ks,
                        "--ks-pass",
                        "pass:android",
                        "--ks-key-alias",
                        "androiddebugkey",
                        "--key-pass",
                        "pass:android",
                        "--out",
                        apk_path,
                        aligned_apk,
                    ],
                    env=env,
                )
            else:
                shutil.copy2(aligned_apk, apk_path)

        print(f"[dex-merge] Updated and signed {apk_path} ({os.path.getsize(apk_path)} bytes)")


if __name__ == "__main__":
    main()
