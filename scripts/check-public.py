#!/usr/bin/python3 -I
"""Is what is in Git fit for other people's eyes? Prints what is not, and ends with 1 then.

  scripts/check-public.py

Looks at the files of the working tree that Git has or would take: private paths, addresses and keys; links to files that are not
there; files too large; words in the app that lack a translation; and labels in the skills ("English" / "ไทย") that the app does not have.
"""
import ipaddress, re, subprocess, sys
from pathlib import Path
from xml.etree import ElementTree

ROOT = Path(__file__).resolve().parent.parent
LOG = {"plan.md"}                       # the private work log: only checked for secrets
SECRETS = {
    "private key": r"-----BEGIN [A-Z ]*PRIVATE KEY",
    "token": r"\b(gh[pousr]_[A-Za-z0-9]{30,}|github_pat_\w{30,}|sk-ant-[\w-]{20,}|AIza[\w-]{35}|tskey-[\w-]{10,}|AKIA[A-Z0-9]{16})",
    "tailnet": r"\b[\w-]+\.ts\.net\b",
    "e-mail": r"\b[\w.+-]+@(gmail|hotmail|outlook|yahoo|icloud)\.com\b",
}
PATHS = r"/(home|Users)/(?!ubuntu\b|vmable\b|user\b|me\b)[a-z][\w-]*/|/run/media/|/tmp/claude"
problems = []


def words(folder):
    tree = ElementTree.parse(ROOT / f"android/app/src/main/res/{folder}/strings.xml")
    out = {}
    for e in tree.getroot().iter("string"):
        text = re.sub(r"\\(['\"@?])", r"\1", "".join(e.itertext())).replace("\\n", "\n")
        out[e.get("name")] = (text, e.get("translatable") != "false")
    return out


def fits(text, label):
    """[label] is [text] with something in place of its %1$s."""
    plain = re.split(r"%(?:\d+\$)?[+.\d]*[sdf]", text)
    return re.fullmatch(".+?".join(re.escape(p.replace("%%", "%")) for p in plain), label) is not None


names = subprocess.run(["git", "ls-files", "-co", "--exclude-standard", "-z"], cwd=ROOT, capture_output=True, text=True, check=True).stdout
for name in filter(None, names.split("\0")):
    file = ROOT / name
    if not file.is_file() or name == "scripts/check-public.py":
        continue
    if file.stat().st_size > 2_000_000:
        problems.append(f"{name}: {file.stat().st_size >> 20} MB")
    try:
        text = file.read_text()
    except UnicodeDecodeError:
        continue
    for n, line in enumerate(text.split("\n"), 1):
        for what, pattern in SECRETS.items():
            if re.search(pattern, line):
                problems.append(f"{name}:{n}: {what}")
        for ip in re.findall(r"(?<![\d.])100\.\d+\.\d+\.\d+(?![\d.])", line):
            try:
                if ipaddress.ip_address(ip) in ipaddress.ip_network("100.64.0.0/10"):
                    problems.append(f"{name}:{n}: Tailscale address")
            except ValueError:
                pass
        if name not in LOG and re.search(PATHS, line):
            problems.append(f"{name}:{n}: path of one person's computer")
    if name.endswith(".md") and name not in LOG:
        for link in re.findall(r"\]\((?!https?:|#|mailto:)([^)#\s]+)", re.sub(r"```.*?```", "", text, flags=re.S)):
            if not (file.parent / link).exists():
                problems.append(f"{name}: link to {link}, which is not there")
        heads = {re.sub(r"[^\w\- ]", "", h.lower()).replace(" ", "-") for h in re.findall(r"^#+ (.+)$", text, re.M)}
        for link in re.findall(r"\]\(#([^)]+)\)", text):
            if link not in heads and not re.search("[\u0e00-\u0e7f]", link):
                problems.append(f"{name}: link to #{link}, which is not there")

en, th = words("values"), words("values-th")
problems += [f"values-th: {k} is missing" for k, (_, translate) in en.items() if translate and k not in th]
pairs = 0
for file in [ROOT / "claude_auto_install.md", *sorted((ROOT / "skills").glob("claude_*.md"))]:
    for a, b in re.findall(r'"([^"\n]+)" / "([^"\n]+)"', file.read_text()):
        if (a, b) == ("English", "Thai"):
            continue
        pairs += 1
        if not any(fits(t, a) and fits(th.get(k, (t,))[0], b) for k, (t, _) in en.items()):
            problems.append(f'{file.relative_to(ROOT)}: the app has no "{a}" / "{b}"')

print("\n".join(problems) or f"nothing found; {pairs} labels in the skills are as in the app")
sys.exit(bool(problems))
