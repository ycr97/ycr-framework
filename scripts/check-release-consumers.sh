#!/usr/bin/env bash
set -euo pipefail
python3 - <<'PY'
import hashlib, json, os, subprocess, tempfile
from pathlib import Path
G, VER = "io.github.ycr97", "1.0.0-rc1"
CASES = (
    ("boot-framework", (("org.springframework.boot", "spring-boot-dependencies", "4.1.2"), (G, "ycr-framework-bom", VER)), ("ycr-starter-security",)),
    ("platform-framework", ((G, "ycr-platform-bom", VER), (G, "ycr-framework-bom", VER)), ("ycr-starter-security",)),
    ("platform-cloud", ((G, "ycr-platform-bom", VER), (G, "ycr-cloud-bom", VER)), ("ycr-starter-security", "ycr-starter-cloud-rpc")),
)
cand = Path(os.environ["YCR_CANDIDATE_REPO"]).resolve()
if not (cand / "io/github/ycr97").is_dir():
    raise SystemExit(f"YCR_CANDIDATE_REPO not a dir: {cand}")
ev_dir = Path(os.environ["YCR_RELEASE_EVIDENCE_DIR"]).resolve()
ev_dir.mkdir(parents=True, exist_ok=True)
settings = str(Path(s).resolve()) if (s := os.environ.get("YCR_MAVEN_SETTINGS", "").strip()) else ""
jdk = 21

def sha256(p):
    return hashlib.sha256(p.read_bytes()).hexdigest()

# 三组共享同一份输入摘要，拒绝验证过程中替换的制品。
artifacts = {p.relative_to(cand).as_posix(): sha256(p)
             for p in (cand / "io/github/ycr97").glob(f"*/{VER}/*") if p.suffix in {".jar", ".pom"}}
if (cand / "SHA256SUMS").exists():
    for line in (cand / "SHA256SUMS").read_text().splitlines():
        digest, path = line.split(maxsplit=1)
        if artifacts.get(path) != digest:
            raise SystemExit(f"candidate manifest mismatch: {path}")

def run(cmd, cwd, log):
    log.append(f"$ {' '.join(cmd)}\n")
    p = subprocess.run(cmd, cwd=cwd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    log.append(p.stdout)
    if p.returncode != 0:
        raise RuntimeError(f"command failed ({p.returncode}): {' '.join(cmd)}")
    return p.stdout

def render_pom(name, imports, deps):
    boms = "\n".join(f"    <dependency><groupId>{g}</groupId><artifactId>{a}</artifactId><version>{v}</version><type>pom</type><scope>import</scope></dependency>" for g, a, v in imports)
    dxml = "\n".join(f"    <dependency><groupId>{G}</groupId><artifactId>{a}</artifactId></dependency>" for a in deps)
    return (
        f'<project xmlns="http://maven.apache.org/POM/4.0.0"><modelVersion>4.0.0</modelVersion>\n'
        f'  <groupId>verify.consumer</groupId><artifactId>{name}</artifactId><version>0.0.1</version>\n'
        f'  <properties><project.build.sourceEncoding>UTF-8</project.build.sourceEncoding></properties>\n'
        f'  <repositories><repository><id>ycr-candidate</id><url>{cand.as_uri()}</url><releases><enabled>true</enabled></releases><snapshots><enabled>false</enabled></snapshots></repository></repositories>\n'
        f'  <dependencyManagement><dependencies>\n{boms}\n  </dependencies></dependencyManagement>\n'
        f'  <dependencies>\n{dxml}\n  </dependencies>\n'
        '  <build><plugins>\n'
        '    <plugin><artifactId>maven-resources-plugin</artifactId><version>3.3.1</version></plugin>\n'
        f'    <plugin><artifactId>maven-compiler-plugin</artifactId><version>3.13.0</version><configuration><release>{jdk}</release></configuration></plugin>\n'
        '  </plugins></build>\n'
        f'</project>\n'
    )

summary, failed = {"candidate_repo": str(cand), "version": VER, "cases": []}, False
for name, imports, deps in CASES:
    log, rec = [], {"name": name, "status": "FAIL", "imports": [":".join(x) for x in imports], "deps": list(deps)}
    try:
        with tempfile.TemporaryDirectory(prefix=f"ycr-{name}-") as td:
            work = Path(td).resolve()
            repo, ycr_m2, cp_file = work / "m2", work / "m2/io/github/ycr97", work / "cp.txt"
            pom_xml = render_pom(name, imports, deps)
            (work / "pom.xml").write_text(pom_xml, encoding="utf-8")
            (ev_dir / f"{name}.pom.xml").write_text(pom_xml, encoding="utf-8")
            mvn = ["mvn", "-B", "-ntp"] + (["-s", settings] if settings else []) + [f"-Dmaven.repo.local={repo}"]
            run(mvn + ["org.apache.maven.plugins:maven-dependency-plugin:3.7.0:build-classpath", f"-Dmdep.outputFile={cp_file}"], work, log)
            cp_raw = cp_file.read_text(encoding="utf-8").strip()
            cp_paths = [Path(x).resolve() for x in cp_raw.split(os.pathsep) if x]
            if not cp_paths or not all(p.is_relative_to(repo) for p in cp_paths):
                raise RuntimeError("classpath entry outside fresh maven.repo.local")
            cp_ycr = [p for p in cp_paths if p.is_relative_to(ycr_m2)]
            # 固定公开 API，迁包、丢失传递依赖或响应语义变化都应失败。
            cloud = name == "platform-cloud"
            if not cloud and any(p.name.startswith("ycr-starter-cloud-") for p in cp_ycr):
                raise RuntimeError("Cloud leaked into a standalone Framework consumer")
            r_cls = "com.ycr.framework.core.model.R"
            rpc = "com.ycr.cloud.rpc.client.YcrRpcClientFactory.class.getName();" if cloud else ""
            src = work / "src/main/java/Main.java"
            src.parent.mkdir(parents=True, exist_ok=True)
            src.write_text(f'''public class Main {{
    public static void main(String[] args) {{
        com.ycr.framework.security.annotation.RequirePermission.class.getName();
        {rpc}
        var response = {r_cls}.ok("ok");
        if (!response.isSuccess()) throw new AssertionError();
        System.out.println(response.getData());
    }}
}}
''', encoding="utf-8")
            run(mvn + ["compile"], work, log)
            out = run(["java", "-cp", f"{work / 'target/classes'}{os.pathsep}{cp_raw}", "Main"], work, log).strip()
            if out != "ok":
                raise RuntimeError("unexpected consumer output")
            cp_set = set(cp_paths)
            miss_j = [a for a in deps if (ycr_m2 / a / VER / f"{a}-{VER}.jar") not in cp_set]
            miss_b = [b for b in ({a for g, a, _ in imports if g == G} | {"ycr-framework-bom"}) if not (ycr_m2 / b / VER / f"{b}-{VER}.pom").is_file()]
            if miss_j or miss_b:
                raise RuntimeError(f"missing required YCR artifacts: jars={miss_j}, boms={miss_b}")
            verified = {}
            for p in sorted(p for p in ycr_m2.rglob("*") if p.is_file() and p.suffix in {".jar", ".pom"}):
                rel, h = p.relative_to(repo).as_posix(), sha256(p)
                if p.parent.name != VER or h != artifacts.get(rel):
                    raise RuntimeError(f"YCR artifact version/sha256 mismatch: {rel}")
                verified[rel] = h
            rec.update(status="PASS", r_class=r_cls, main_output=out, classpath_ycr=[p.relative_to(repo).as_posix() for p in cp_ycr], cached_ycr_sha256=verified)
    except Exception as e:
        failed, rec["error"] = True, str(e)
        log.append(f"\nERROR: {e}\n")
    finally:
        (ev_dir / f"{name}.log").write_text("".join(log), encoding="utf-8")
        summary["cases"].append(rec)
(ev_dir / "summary.json").write_text(json.dumps(summary, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
if failed:
    raise SystemExit("release consumer verification failed")
PY
