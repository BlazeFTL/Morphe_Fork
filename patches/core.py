import os
import re
from collections import namedtuple


FORK_APP_ID = "app.morphe.manages"
FORK_APP_NAME = "MorpheFork"
FORK_REPO = os.environ.get("FORK_REPO", "").strip()
DEFAULT_UPSTREAM_APP_ID = "app.morphe.manager"


BOM = "\ufeff"
NOTES = []


Fun = namedtuple("Fun", "start name lp rp bo bc eq")


def note(msg):
    NOTES.append(msg)


def mask(src):
    out = list(src)
    n = len(src)

    def blank(a, b):
        for k in range(a, min(b, n)):
            if out[k] != "\n":
                out[k] = " "

    i = 0
    while i < n:
        c = src[i]
        if src.startswith("//", i):
            j = src.find("\n", i)
            j = n if j < 0 else j
            blank(i, j)
            i = j
        elif src.startswith("/*", i):
            depth, j = 1, i + 2
            while j < n and depth:
                if src.startswith("/*", j):
                    depth += 1
                    j += 2
                elif src.startswith("*/", j):
                    depth -= 1
                    j += 2
                else:
                    j += 1
            blank(i, j)
            i = j
        elif src.startswith('"""', i):
            j = src.find('"""', i + 3)
            j = n if j < 0 else j + 3
            blank(i, j)
            i = j
        elif c == '"':
            j = i + 1
            while j < n and src[j] != '"' and src[j] != "\n":
                j += 2 if src[j] == "\\" else 1
            blank(i, j + 1)
            i = j + 1
        elif c == "'":
            mm = re.match(r"'(?:\\u[0-9a-fA-F]{4}|\\.|[^\\'\n])'", src[i:i + 8])
            if mm:
                blank(i, i + mm.end())
                i += mm.end()
            else:
                i += 1
        else:
            i += 1
    return "".join(out)


PAIRS = {"(": ")", "{": "}", "[": "]"}


def match_close(m, i):
    open_c = m[i]
    close_c = PAIRS[open_c]
    depth = 0
    for j in range(i, len(m)):
        if m[j] == open_c:
            depth += 1
        elif m[j] == close_c:
            depth -= 1
            if depth == 0:
                return j
    return -1


def balanced(m):
    stack = []
    for c in m:
        if c in PAIRS:
            stack.append(PAIRS[c])
        elif c in ")}]":
            if not stack or stack.pop() != c:
                return False
    return not stack


def line_start(s, i):
    return s.rfind("\n", 0, i) + 1


def line_end(s, i):
    j = s.find("\n", i)
    return len(s) if j < 0 else j


def indent_of(s, i):
    return re.match(r"[ \t]*", s[line_start(s, i):]).group(0)


def reindent(text, ind):
    return "\n".join(ind + l if l.strip() else l for l in text.split("\n"))


def split_top(text):
    parts, depth, last = [], 0, 0
    for i, c in enumerate(text):
        if c in "([{":
            depth += 1
        elif c in ")]}":
            depth -= 1
        elif c == "," and depth == 0:
            parts.append(text[last:i])
            last = i + 1
    parts.append(text[last:])
    return parts


def annotation_start(src, pos):
    ls = line_start(src, pos)
    while ls > 0:
        pls = line_start(src, ls - 1)
        if src[pls:ls].strip().startswith("@"):
            ls = pls
        else:
            break
    return ls


def doc_start(src, pos):
    ls = annotation_start(src, pos)
    if ls > 0:
        pls = line_start(src, ls - 1)
        if src[pls:ls].strip().endswith("*/"):
            k = src.rfind("/*", 0, ls)
            if k >= 0:
                return line_start(src, k)
    return ls


_FUN_RX = re.compile(r"\bfun\s+(?:<[^>\n]*>\s*)?(?:[\w.]+\.)?(\w+)\s*\(")
_AFTER_PARAMS = re.compile(r"\s*(?::[^{=]*)?(\{|=)")


def all_funs(m):
    out = []
    for mm in _FUN_RX.finditer(m):
        lp = mm.end() - 1
        rp = match_close(m, lp)
        if rp < 0:
            continue
        bo = bc = eq = None
        t = _AFTER_PARAMS.match(m, rp + 1)
        if t:
            if t.group(1) == "{":
                bo = t.end() - 1
                bc = match_close(m, bo)
            else:
                eq = t.end() - 1
        out.append(Fun(mm.start(), mm.group(1), lp, rp, bo, bc, eq))
    return out


def find_funs(m, name):
    return [f for f in all_funs(m) if f.name == name]


def one(items):
    return items[0] if len(items) == 1 else None


def fun_end(m, f):
    if f.bo is not None:
        return f.bc
    k = m.find("{", f.eq)
    nl = m.find("\n", f.eq)
    if k != -1 and (nl == -1 or k < nl):
        return match_close(m, k)
    return nl if nl != -1 else len(m) - 1


def enclosing_fun(m, pos):
    best = None
    for f in all_funs(m):
        if f.bo is not None and f.bo < pos < f.bc:
            if best is None or f.bo > best.bo:
                best = f
    return best


def find_calls(m, name, lo=0, hi=None):
    hi = len(m) if hi is None else hi
    out = []
    for mm in re.finditer(r"(?<![\w.])" + re.escape(name) + r"\s*\(", m[lo:hi]):
        s = lo + mm.start()
        if re.search(r"(?:^|\W)fun\s+$", m[max(0, s - 8):s]):
            continue
        out.append(lo + mm.end() - 1)
    return out


def anchor(m, rx, which=None):
    hits = list(re.finditer(rx, m, re.M))
    if which is None:
        return hits[0] if len(hits) == 1 else None
    return hits[which] if len(hits) > which else None


def insert_after_line(src, m, rx, text, which=None, extra=""):
    h = anchor(m, rx, which)
    if not h:
        return None
    ind = indent_of(src, h.start()) + extra
    e = line_end(src, h.end())
    return src[:e] + "\n" + reindent(text, ind) + src[e:]


def insert_before_line(src, m, rx, text, which=None):
    h = anchor(m, rx, which)
    if not h:
        return None
    s = line_start(src, h.start())
    ind = indent_of(src, h.start())
    return src[:s] + reindent(text, ind) + "\n" + src[s:]


def add_first_arg(src, m, lp, text, marker=None):
    rp = match_close(m, lp)
    if rp < 0:
        return None
    if marker and re.search(marker, m[lp:rp]):
        return src
    mm = re.match(r"(?:[ \t]*\n)+", src[lp + 1:rp])
    if not mm:
        return None
    s = lp + 1 + mm.end()
    ind = indent_of(src, s)
    return src[:s] + reindent(text, ind) + "\n" + src[s:]


def add_last_param(src, m, f, text, marker):
    if re.search(marker, m[f.lp:f.rp]):
        return src
    region = m[f.lp + 1:f.rp]
    if "\n" not in region:
        head = src[:f.rp].rstrip()
        sep = "" if head.endswith("(") else " " if head.endswith(",") else ", "
        return head + sep + " ".join(text.split("\n")).rstrip(",") + src[f.rp:]
    end = len(region.rstrip())
    ls = region.rfind("\n", 0, end) + 1
    if ls == 0 and "\n" not in region[:end]:
        return None
    last = region[ls:end]
    if not re.match(r"\s*(?:vararg\s+|noinline\s+|crossinline\s+)?\w+\s*:", last):
        return None
    s = f.lp + 1 + ls
    ind = indent_of(src, s)
    return src[:s] + reindent(text, ind) + "\n" + src[s:]


def package_of(text):
    mm = re.search(r"^package\s+([\w.]+)", text, re.M)
    return mm.group(1) if mm else None


def ensure_import(src, fq):
    if re.search(r"^import\s+" + re.escape(fq) + r"\s*$", src, re.M):
        return src
    pkg, _, _ = fq.rpartition(".")
    if package_of(src) == pkg:
        return src
    if re.search(r"^import\s+" + re.escape(pkg) + r"\.\*\s*$", src, re.M):
        return src
    lines = src.split("\n")
    imports = [i for i, l in enumerate(lines) if l.startswith("import ")]
    line = "import " + fq
    if not imports:
        pk = next((i for i, l in enumerate(lines) if l.startswith("package ")), None)
        if pk is None:
            return None
        lines[pk + 1:pk + 1] = ["", line]
        return "\n".join(lines)
    for i in imports:
        if lines[i][7:].strip() > fq:
            lines.insert(i, line)
            return "\n".join(lines)
    lines.insert(imports[-1] + 1, line)
    return "\n".join(lines)


def imp(fq):
    return lambda src: ensure_import(src, fq)


def sub_once(src, rx, repl, flags=0):
    hits = list(re.finditer(rx, src, flags))
    if len(hits) != 1:
        return None
    h = hits[0]
    return src[:h.start()] + h.expand(repl) + src[h.end():]


# ---------------------------------------------------------------- select APK button / patch update interval

def add_last_arg(src, m, lp, text, marker):
    rp = match_close(m, lp)
    if rp < 0:
        return None
    if re.search(marker, m[lp:rp]):
        return src
    mm = re.match(r"[ \t]*\n([ \t]*)", src[lp + 1:rp])
    if not mm:
        return None
    ind = mm.group(1)
    end = lp + 1 + len(m[lp + 1:rp].rstrip())
    if m[end - 1] == ",":
        return src[:end] + "\n" + ind + text + "," + src[end:]
    return src[:end] + ",\n" + ind + text + src[end:]


def landscape_only_action(click_rx):
    """Wraps the one TitleAction whose arguments match click_rx in `if (isLandscape())`."""
    def fn(src):
        m = mask(src)
        hits = []
        for lp in find_calls(m, "TitleAction"):
            rp = match_close(m, lp)
            if rp > 0 and re.search(click_rx, m[lp:rp]):
                hits.append((lp, rp))
        if len(hits) != 1:
            return None
        lp, rp = hits[0]
        start = m.rfind("TitleAction", 0, lp)
        s = line_start(src, start)
        if src[s:start].strip() or src[rp + 1:line_end(src, rp)].strip():
            return None
        if re.search(r"\bif\s*\(\s*isLandscape\(\)\s*\)\s*\{\s*$", m[:s]):
            return src
        ind = indent_of(src, start)
        block = reindent(src[s:rp + 1], "    ")
        return src[:s] + ind + "if (isLandscape()) {\n" + block + "\n" + ind + "}" + src[rp + 1:]
    return fn


# ---------------------------------------------------------------- SettingComponents

def _single_fun(src, name):
    m = mask(src)
    f = one(find_funs(m, name))
    return m, f


def _run_steps(src, steps):
    out = src
    for step in steps:
        out = step(out)
        if out is None:
            return None
    return out


def _replace_in_fun(src, name, steps):
    for rx, repl in steps:
        m = mask(src)
        f = one(find_funs(m, name))
        if not f or f.bo is None:
            return None
        hits = list(re.finditer(rx, m[f.bo:f.bc], re.M))
        if len(hits) != 1:
            return None
        h = hits[0]
        a, b = f.bo + h.start(), f.bo + h.end()
        src = src[:a] + h.expand(repl) + src[b:]
    return src


class Workspace:
    def __init__(self, root):
        self.root = root
        self.main = root / "app" / "src" / "main"
        self.orig = {}
        self.cur = {}
        self.fmt = {}
        for p in sorted(self.main.rglob("*.kt")):
            self.load(p)

    def load(self, p):
        raw = p.read_bytes().decode("utf-8")
        bom = raw.startswith(BOM)
        if bom:
            raw = raw[1:]
        crlf = "\r\n" in raw
        text = raw.replace("\r\n", "\n")
        self.orig[p] = text
        self.cur[p] = text
        self.fmt[p] = (bom, crlf)

    def ensure(self, p):
        if p not in self.cur and p.is_file():
            self.load(p)
        return p in self.cur

    def get(self, p):
        return self.cur[p]

    def set(self, p, text):
        self.cur[p] = text

    def kt_paths(self):
        return [p for p in self.cur if p.suffix == ".kt"]

    def add_new(self, p, text):
        self.orig.setdefault(p, None)
        self.cur[p] = text
        self.fmt.setdefault(p, (False, False))

    def find(self, rx, hint=None, exclude=(), multi=False):
        flags = re.M
        if hint is not None and not multi:
            h = self.root / hint
            if self.ensure(h) and re.search(rx, mask(self.cur[h]), flags):
                return [h]
        hits = [p for p in self.kt_paths()
                if p not in exclude and self.orig.get(p) is not None and re.search(rx, mask(self.orig[p]), flags)]
        return hits

    def write(self, p):
        text = self.cur[p]
        bom, crlf = self.fmt[p]
        if crlf:
            text = text.replace("\n", "\r\n")
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_bytes(((BOM if bom else "") + text).encode("utf-8"))


P = "app/src/main/java/app/morphe/manager/"


def find_outside_app(ws, rx):
    skip = {"build", "node_modules", "test", "androidTest", ".git", ".gradle"}
    for p in sorted(ws.root.rglob("*.kt")):
        rel = p.relative_to(ws.root).parts
        if skip.intersection(rel) or p.is_relative_to(ws.main):
            continue
        text = p.read_bytes().decode("utf-8").lstrip(BOM).replace("\r\n", "\n")
        if re.search(rx, mask(text), re.M):
            return p, text
    return None
