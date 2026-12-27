import re

from core import (
    find_calls, find_funs, indent_of, insert_after_line, line_end, line_start, mask, match_close, note, one,
    reindent, split_top,
)
from strings import ICON


# ---------------------------------------------------------------- AdvancedTabContent

SWITCH_ITEM = """SettingsSwitchItem(
    checked = skipApkSigning,
    onToggle = { settingsViewModel.setSkipApkSigning(!skipApkSigning) },
    icon = @@ICON_LOCK_OPEN@@,
    title = stringResource(R.string.settings_advanced_skip_signing),
    subtitle = stringResource(R.string.settings_advanced_skip_signing_description)
)
"""


def adv_state(src):
    m = mask(src)
    if re.search(r"\bval\s+skipApkSigning\s+by\b", m):
        return src
    text = "val skipApkSigning by prefs.skipApkSigning.getAsState()"
    r = insert_after_line(src, m, r"^[ \t]*val\s+useExpertMode\s+by\s+prefs\.useExpertMode\.getAsState\(\)[ \t]*$", text)
    if r is not None:
        return r
    return insert_after_line(src, m, r"^[ \t]*val\s+\w+\s+by\s+prefs\.\w+\.getAsState\(\)[ \t]*$", text, which=0)


def adv_switch(src):
    m = mask(src)
    if "R.string.settings_advanced_skip_signing" in m:
        return src
    # Older layouts separate rows with dividers, the grouped rows of newer ones do not
    SWITCH = SWITCH_ITEM.replace("@@ICON_LOCK_OPEN@@", ICON["LOCK_OPEN"]) + ("\nSettingsDivider()\n" if "SettingsDivider(" in m else "")
    hits = list(re.finditer(r"^[ \t]*GitHubPatSettingsItem\s*\(", m, re.M))
    if len(hits) == 1:
        s = line_start(src, hits[0].start())
        ind = indent_of(src, s)
        if s > 0:
            pls = line_start(src, s - 1)
            if src[pls:s].strip().startswith("//"):
                s = pls
        return src[:s] + reindent(SWITCH, ind) + "\n" + src[s:]
    h = re.search(
        r"if\s*\(\s*expertMode\s*\)\s*\{[ \t]*\n[ \t]*Column\([^\n]*\{[ \t]*\n([ \t]*)SettingsGroup\s*\{[ \t]*\n", m)
    if not h:
        return None
    ind = h.group(1) + "    "
    return src[:h.end()] + reindent(SWITCH, ind) + "\n" + src[h.end():]


PATCHING_SWITCH_ITEM = """FoldingVisibility(visible = useExpertMode) {
    SettingsSwitchItem(
        checked = skipApkSigning,
        onToggle = { @@VM@@.setSkipApkSigning(!skipApkSigning) },
        icon = @@ICON_LOCK_OPEN@@,
        title = stringResource(R.string.settings_advanced_skip_signing),
        subtitle = stringResource(R.string.settings_advanced_skip_signing_description)
    )
}"""


def _patching_section(src):
    m = mask(src)
    f = one(find_funs(m, "PatchingSection"))
    if not f or f.bo is None:
        return m, None
    return m, f


def patching_state(src):
    m, f = _patching_section(src)
    if not f:
        return None
    body = m[f.bo:f.bc]
    if re.search(r"\bval\s+skipApkSigning\s+by\b", body):
        return src
    h = re.search(r"^[ \t]*val\s+useExpertMode\s+by\s+([\w.]+)\.useExpertMode\.getAsState\(\)[ \t]*$", body, re.M)
    if not h:
        return None
    a = f.bo + h.start()
    e = line_end(src, f.bo + h.end())
    text = "val skipApkSigning by %s.skipApkSigning.getAsState()" % h.group(1)
    return src[:e] + "\n" + indent_of(src, a) + text + src[e:]


def patching_switch(src):
    m, f = _patching_section(src)
    if not f:
        return None
    if "R.string.settings_advanced_skip_signing" in m[f.bo:f.bc]:
        return src
    vm = re.search(r"\b(\w+)\.prefs\.useExpertMode\b", m[f.bo:f.bc])
    if not vm:
        return None
    for lp in find_calls(m, "SettingsSwitchItem", f.bo, f.bc):
        rp = match_close(m, lp)
        if rp > 0 and re.search(r"\bchecked\s*=\s*useExpertMode\b", m[lp:rp]):
            text = PATCHING_SWITCH_ITEM.replace("@@VM@@", vm.group(1)).replace("@@ICON_LOCK_OPEN@@", ICON["LOCK_OPEN"])
            e = line_end(src, rp)
            return src[:e] + "\n" + reindent(text, indent_of(src, lp)) + src[e:]
    return None


def fix_duplicate_strip_toggle(ws, adv_path):
    rx = re.compile(r"R\.string\.settings_advanced_strip_unused_libs\b")
    others = 0
    for p in ws.kt_paths():
        if p != adv_path and "/ui/" in p.as_posix():
            others += len(rx.findall(mask(ws.get(p))))
    src = ws.get(adv_path)
    m = mask(src)
    in_adv = len(rx.findall(m))
    keep = 0 if others else 1
    if in_adv <= keep:
        return
    removed = 0
    while len(rx.findall(m)) > keep:
        hits = list(rx.finditer(m))
        h = hits[-1]
        calls = find_calls(m, "SettingsSwitchItem", 0, h.start())
        if not calls:
            break
        lp = calls[-1]
        rp = match_close(m, lp)
        if not (lp < h.start() < rp):
            break
        a = line_start(src, m.rfind("SettingsSwitchItem", 0, lp + 1))
        b = line_end(src, rp)
        while a > 0:
            pls = line_start(src, a - 1)
            if src[pls:a].strip().startswith("//"):
                a = pls
            else:
                break
        src = src[:a] + src[min(b + 1, len(src)):]
        m = mask(src)
        removed += 1
    if not removed:
        return
    src = re.sub(r"([ \t]*SettingsDivider\(\)[ \t]*\n)(?:[ \t]*\n)*[ \t]*SettingsDivider\(\)[ \t]*\n", r"\1", src)
    src = re.sub(r"\n(?:[ \t]*\n)*[ \t]*SettingsDivider\(\)[ \t]*\n(?:[ \t]*\n)*([ \t]*\})", r"\n\1", src)
    src = re.sub(r"(SettingsGroup\s*\{[ \t]*\n)(?:[ \t]*\n)*[ \t]*SettingsDivider\(\)[ \t]*\n(?:[ \t]*\n)?", r"\1", src)
    unused = re.sub(r"^[ \t]*val\s+stripUnusedNativeLibs\s+by[^\n]*$", "", mask(src), flags=re.M)
    if not re.search(r"\bstripUnusedNativeLibs\b", unused):
        src = re.sub(r"^[ \t]*val\s+stripUnusedNativeLibs\s+by\s+[^\n]*\n", "", src, flags=re.M)
    ws.set(adv_path, src)
    note("removed duplicate 'Optimize for device architecture' toggle from Expert settings (kept in Patcher options)")


# ---------------------------------------------------------------- PatcherWorker

def worker_sign(src):
    m = mask(src)
    if "SignatureRestorer.restore(" in m:
        return src
    hits = list(re.finditer(r"^([ \t]*)keystoreManager\.sign\(([^\n]*)\)[ \t]*$", m, re.M))
    if "SplitArchive.isSplitArchive(" in m:
        split_cls = "SplitArchive"
    elif "SplitApkPreparer" in m:
        split_cls = "SplitApkPreparer"
    else:
        return None
    if len(hits) != 1 or not re.search(r"\bval\s+inputFile\b", m):
        return None
    h = hits[0]
    ind = h.group(1)
    sign_args = src[h.start(2):h.end(2)]
    parts = [x.strip() for x in split_top(sign_args)]
    if len(parts) == 1 and parts[0]:
        a_in = a_out = parts[0]
        in_place = True
    elif len(parts) >= 2:
        a_in, a_out = parts[0], parts[1]
        in_place = False
    else:
        return None

    decl = "val skipSigning = prefs.skipApkSigning.get() && prefs.useExpertMode.get()"
    hoist = None
    ls = line_start(m, h.start())
    k = ls
    while k > 0:
        pls = line_start(m, k - 1)
        line = m[pls:k]
        k = pls
        if not line.strip():
            continue
        lind = re.match(r"[ \t]*", line).group(0)
        if len(lind) < len(ind) and line.rstrip().endswith("{"):
            if "measureTime" in line:
                hoist = pls
            break
    notif = None
    region_start = h.start()
    if hoist is None and region_start > 0:
        pls = line_start(src, region_start - 1)
        prev = m[pls:region_start]
        if re.match(r"\s*updatePatcherNotification\(.*signingApkLabel.*\)\s*$", prev):
            notif = src[pls:region_start].strip()
            region_start = pls

    lines = [
        "if (skipSigning) {",
        "    if (%s.isSplitArchive(inputFile)) {" % split_cls,
        '        args.logger.warn("Signing skipped, but the input was a split bundle: merging already cleared the original META-INF, so there is nothing to restore")',
    ]
    if not in_place:
        lines.append("        %s.copyTo(%s, overwrite = true)" % (a_in, a_out))
    lines += [
        "    } else {",
        '        args.logger.info("Signing skipped by user preference, restoring original META-INF")',
        "        withContext(Dispatchers.IO) {",
        "            SignatureRestorer.restore(inputFile, %s, %s)" % (a_in, a_out),
        "        }",
        "    }",
        "} else {",
    ]
    if notif:
        lines.append("    " + notif)
    lines += ["    keystoreManager.sign(%s)" % sign_args, "}"]
    block = reindent("\n".join(lines), ind)

    if hoist is not None:
        out = src[:region_start] + block + src[h.end():]
        hind = indent_of(src, hoist)
        return out[:hoist] + hind + decl + "\n" + out[hoist:]
    return src[:region_start] + reindent(decl, ind) + "\n" + block + src[h.end():]


def worker_autoinstall(src):
    m = mask(src)
    if re.search(r"\bautoInstallPending\s*=\s*!skipSigning\s*&&", m):
        return src
    decl = re.search(r"^([ \t]*)val\s+skipSigning\b", m, re.M)
    hits = list(re.finditer(r"^([ \t]*)autoInstallPending\s*=\s*installerManager\.autoInstallAllowed\(", m, re.M))
    if not decl or len(hits) != 1:
        return None
    h = hits[0]
    if len(h.group(1)) < len(decl.group(1)):
        return None
    pos = m.index("installerManager.autoInstallAllowed(", h.start())
    return src[:pos] + "!skipSigning && " + src[pos:]


# ---------------------------------------------------------------- new files

SIGNATURE_RESTORER = r'''package @@PKG@@

import java.io.BufferedOutputStream
import java.io.File
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

object SignatureRestorer {
    private const val BLOCK_MAGIC = "APK Sig Block 42"

    fun restore(original: File, patched: File, output: File) {
        val merged = File.createTempFile("metainf-restored-", ".apk", patched.parentFile)
        try {
            mergeOriginalMetaInf(original, patched, merged)
            val block = readSigningBlock(original)
            if (block == null) {
                merged.copyTo(output, overwrite = true)
            } else {
                graftSigningBlock(block, merged, output)
            }
        } finally {
            merged.delete()
        }
    }

    private fun mergeOriginalMetaInf(original: File, patched: File, output: File) {
        val metaInf = LinkedHashMap<String, ByteArray>()
        ZipFile(original).use { src ->
            src.entries().asSequence()
                .filter { !it.isDirectory && it.name.startsWith("META-INF/") }
                .forEach { metaInf[it.name] = src.getInputStream(it).readBytes() }
        }
        ZipFile(patched).use { src ->
            ZipOutputStream(BufferedOutputStream(output.outputStream())).use { zos ->
                src.entries().asSequence()
                    .filter { !it.isDirectory && it.name !in metaInf }
                    .forEach { entry ->
                        val outEntry = ZipEntry(entry.name)
                        if (entry.method == ZipEntry.STORED) {
                            outEntry.method = ZipEntry.STORED
                            outEntry.size = entry.size
                            outEntry.crc = entry.crc
                        }
                        zos.putNextEntry(outEntry)
                        src.getInputStream(entry).use { it.copyTo(zos) }
                        zos.closeEntry()
                    }
                metaInf.forEach { (name, bytes) ->
                    zos.putNextEntry(ZipEntry(name))
                    zos.write(bytes)
                    zos.closeEntry()
                }
            }
        }
    }

    private fun readSigningBlock(apk: File): ByteArray? {
        RandomAccessFile(apk, "r").use { f ->
            val eocd = findEocd(f) ?: return null
            val cdOffset = readU32(f, eocd + 16)
            if (cdOffset < 32 || cdOffset > f.length()) return null
            f.seek(cdOffset - 16)
            val magic = ByteArray(16)
            f.readFully(magic)
            if (String(magic, Charsets.US_ASCII) != BLOCK_MAGIC) return null
            val size = readU64(f, cdOffset - 24)
            val blockStart = cdOffset - 8 - size
            if (blockStart < 0) return null
            if (readU64(f, blockStart) != size) return null
            f.seek(blockStart)
            val block = ByteArray((size + 8).toInt())
            f.readFully(block)
            return block
        }
    }

    private fun graftSigningBlock(block: ByteArray, zip: File, out: File) {
        RandomAccessFile(zip, "r").use { f ->
            val eocd = findEocd(f) ?: run {
                zip.copyTo(out, overwrite = true)
                return
            }
            val cdOffset = readU32(f, eocd + 16)
            val total = f.length()
            out.outputStream().buffered().use { o ->
                copyRange(f, o, 0, cdOffset)
                o.write(block)
                copyRange(f, o, cdOffset, eocd)
                val tail = ByteArray((total - eocd).toInt())
                f.seek(eocd)
                f.readFully(tail)
                ByteBuffer.wrap(tail).order(ByteOrder.LITTLE_ENDIAN)
                    .putInt(16, (cdOffset + block.size).toInt())
                o.write(tail)
            }
        }
    }

    private fun findEocd(f: RandomAccessFile): Long? {
        val len = f.length()
        val start = maxOf(0L, len - 22 - 65535)
        val buf = ByteArray((len - start).toInt())
        f.seek(start)
        f.readFully(buf)
        for (i in buf.size - 22 downTo 0) {
            if (buf[i].toInt() == 0x50 &&
                buf[i + 1].toInt() == 0x4b &&
                buf[i + 2].toInt() == 0x05 &&
                buf[i + 3].toInt() == 0x06
            ) {
                return start + i
            }
        }
        return null
    }

    private fun readU32(f: RandomAccessFile, pos: Long): Long {
        val b = ByteArray(4)
        f.seek(pos)
        f.readFully(b)
        var v = 0L
        for (i in 3 downTo 0) {
            v = (v shl 8) or (b[i].toInt() and 0xff).toLong()
        }
        return v
    }

    private fun readU64(f: RandomAccessFile, pos: Long): Long {
        val b = ByteArray(8)
        f.seek(pos)
        f.readFully(b)
        var v = 0L
        for (i in 7 downTo 0) {
            v = (v shl 8) or (b[i].toInt() and 0xff).toLong()
        }
        return v
    }

    private fun copyRange(f: RandomAccessFile, out: OutputStream, from: Long, to: Long) {
        f.seek(from)
        var remaining = to - from
        val buf = ByteArray(64 * 1024)
        while (remaining > 0) {
            val read = f.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
            if (read < 0) break
            out.write(buf, 0, read)
            remaining -= read
        }
    }
}
'''
