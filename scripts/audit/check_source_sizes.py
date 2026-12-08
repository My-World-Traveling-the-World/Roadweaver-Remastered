"""检查全部维护代码的千行上限，Java与PowerShell使用各自正式词法器。"""
import ast
import io
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tokenize

ROOT = Path(__file__).resolve().parents[2]
EXPORTS = ["--add-exports=jdk.compiler/com.sun.tools.javac.parser=ALL-UNNAMED",
           "--add-exports=jdk.compiler/com.sun.tools.javac.util=ALL-UNNAMED"]
EXTENSIONS = {".java", ".cl", ".gradle", ".py", ".ps1", ".bat", ".cmd"}
SOURCE_PROBE = ROOT / "common/src/test/java/net/shiroha233/roadweaver/architecture/SourceCodeLines.java"


def c_style_lines(source):
    # 先识别完整字符串，字符串中的注释符号不能截断真实代码。
    tokens = re.compile(r'""".*?"""|\'\'\'.*?\'\'\'|"(?:\\.|[^"\\])*"|'
                        r"'(?:\\.|[^'\\])*'|(?P<comment>/\*.*?\*/|//[^\n]*)", re.S)
    cleaned = tokens.sub(lambda token: re.sub(r"[^\n]", " ", token[0])
                         if token.group("comment") is not None else token[0], source)
    return sum(bool(line.strip()) for line in cleaned.splitlines())


def python_lines(source):
    documentation = set()
    for node in ast.walk(ast.parse(source)):
        if isinstance(node, (ast.Module, ast.ClassDef, ast.FunctionDef, ast.AsyncFunctionDef)):
            body = node.body
            if body and isinstance(body[0], ast.Expr) and isinstance(body[0].value, ast.Constant):
                if isinstance(body[0].value.value, str):
                    documentation.update(range(body[0].lineno, body[0].end_lineno + 1))
    lines = set()
    ignored = {tokenize.ENCODING, tokenize.COMMENT, tokenize.NL, tokenize.NEWLINE,
               tokenize.INDENT, tokenize.DEDENT, tokenize.ENDMARKER}
    for token in tokenize.generate_tokens(io.StringIO(source).readline):
        if token.type not in ignored:
            lines.update(range(token.start[0], token.end[0] + 1))
    return len(lines - documentation)


def maintained_files():
    result = subprocess.run(["git", "ls-files", "--cached", "--others", "--exclude-standard", "-z"],
                            cwd=ROOT, capture_output=True, check=True)
    return sorted({ROOT / name for name in result.stdout.decode("utf-8").split("\0")
                   if name and Path(name).suffix in EXTENSIONS and (ROOT / name).is_file()})


def java_counts(files, work):
    java_home = os.environ.get("JAVA_HOME")
    executable = ".exe" if os.name == "nt" else ""
    javac = str(Path(java_home) / "bin" / ("javac" + executable)) if java_home else shutil.which("javac")
    java = str(Path(java_home) / "bin" / ("java" + executable)) if java_home else shutil.which("java")
    if not javac or not java:
        raise RuntimeError("源码词法检查需要JDK21")
    subprocess.run([javac, *EXPORTS, "-encoding", "UTF-8", "-d", str(work), str(SOURCE_PROBE)],
                   capture_output=True, check=True)
    result = subprocess.run([java, *EXPORTS, "-cp", str(work),
                             "net.shiroha233.roadweaver.architecture.SourceCodeLines"],
                            input="".join(str(file) + "\n" for file in files).encode("utf-8"),
                            capture_output=True, check=True)
    values = [int(line.split(",")[1]) for line in result.stdout.decode("ascii").splitlines()]
    return dict(zip(files, values, strict=True))


def powershell_counts(files, work):
    if not files:
        return {}
    manifest = work / "powershell-input.json"
    manifest.write_text(json.dumps([str(file) for file in files]), encoding="utf-8")
    shell = shutil.which("pwsh") or shutil.which("powershell")
    if not shell:
        raise RuntimeError("PowerShell脚本检查需要PowerShell正式解析器")
    result = subprocess.run([shell, "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass",
                             "-File", str(ROOT / "scripts/audit/Measure-PowerShellSource.ps1"),
                             "-Manifest", str(manifest)], capture_output=True, check=True)
    return {Path(row["path"]): row["code_lines"] for row in json.loads(result.stdout.decode("utf-8-sig"))}


def main():
    # 计数器先通过独立夹具，避免字符串中的注释标记被错误忽略。
    assert c_style_lines('#define N 1\n/* 注释 */\nchar* s="https://x/*数据*/";') == 2
    assert c_style_lines("def s = '''\n// 字符串数据\n'''\n// 注释") == 3
    assert python_lines('"""模块说明"""\n# 注释\nx = "# 字符串数据"\n') == 1
    work = ROOT / "build/source-size-audit"
    work.mkdir(parents=True, exist_ok=True)
    files = maintained_files()
    counts = java_counts([file for file in files if file.suffix == ".java"], work)
    counts.update(powershell_counts([file for file in files if file.suffix == ".ps1"], work))
    for file in files:
        if file in counts:
            continue
        source = file.read_text(encoding="utf-8-sig")
        if file.suffix == ".py":
            counts[file] = python_lines(source)
        elif file.suffix in {".cl", ".gradle"}:
            counts[file] = c_style_lines(source)
        else:
            counts[file] = sum(bool(line.strip()) and not line.lstrip().lower().startswith(("rem ", "@rem ", "::"))
                               for line in source.splitlines())
    rows = [dict(path=file.relative_to(ROOT).as_posix(), code_lines=counts[file]) for file in files]
    violations = [row for row in rows if row["code_lines"] > 1000]
    (work / "results.json").write_text(json.dumps(dict(files=rows, over_1000=violations),
                                                 ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    if violations:
        raise AssertionError("有效代码超过千行，需按职责拆分 " + repr(violations))
    largest = max(rows, key=lambda row: row["code_lines"])
    print(f"[SOURCE-SIZES] PASS files={len(rows)} maximum={largest['code_lines']} file={largest['path']}")


if __name__ == "__main__":
    main()
