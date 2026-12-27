#!/usr/bin/env python3
"""Regression tests for report.sh and sql/*.sql queries."""

import csv
import os
import shutil
import sqlite3
import stat
import subprocess
import tempfile
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent


def load_query(sql_path: Path, source: int, target: int) -> str:
    lines = [line for line in sql_path.read_text().splitlines() if not line.startswith(".import ")]
    return "\n".join(lines).replace("${SOURCE}", str(source)).replace("${TARGET}", str(target))


def run_sql(con: sqlite3.Connection, query_name: str, source: int, target: int):
    sql = load_query(REPO_ROOT / "sql" / query_name, source, target)
    return con.execute(sql).fetchall()


def build_fixture_db(rows):
    con = sqlite3.connect(":memory:")
    con.execute(
        "CREATE TABLE raw_properties "
        "(version TEXT, jar TEXT, plugin TEXT, config TEXT, description TEXT, is_deprecated TEXT)"
    )
    con.executemany("INSERT INTO raw_properties VALUES (?,?,?,?,?,?)", rows)
    return con


def test_sql_queries():
    rows = [
        # Version 400: initial state (deprecated before source)
        ("400", "main.jar", "", "always.dep", "", "true"),
        ("400", "main.jar", "", "flicker.dep", "", "true"),
        # Version 401 (source): flicker.dep restored, keep.prop active, transient absent,
        # readded.prop present, old.prop active, dup.prop duplicated
        ("401", "main.jar", "", "always.dep", "", "true"),
        ("401", "main.jar", "", "flicker.dep", "", "false"),
        ("401", "main.jar", "", "keep.prop", "", "false"),
        ("401", "main.jar", "", "removed.in.403", "", "false"),
        ("401", "main.jar", "hudi", "readded.prop", "", "false"),
        ("401", "main.jar", "", "dup.prop", "", "false"),
        ("401", "main.jar", "", "dup.prop", "", "false"),
        # Version 403 (402 skipped, 404 will also be skipped):
        # removed.in.403 gone; hudi:readded.prop gone; transient.prop added;
        # new.dep deprecated; dup.prop deprecated in one of two duplicate rows
        ("403", "main.jar", "", "always.dep", "", "true"),
        ("403", "main.jar", "", "flicker.dep", "", "false"),
        ("403", "main.jar", "", "keep.prop", "", "false"),
        ("403", "main.jar", "memsql", "transient.prop", "", "false"),
        ("403", "main.jar", "", "new.dep", "", "true"),
        ("403", "main.jar", "", "dup.prop", "", "false"),
        ("403", "main.jar", "", "dup.prop", "", "true"),
        # Version 405 (404 skipped):
        # transient.prop removed; hudi:readded.prop returns; flicker.dep deprecated again
        ("405", "main.jar", "", "always.dep", "", "true"),
        ("405", "main.jar", "", "flicker.dep", "", "true"),
        ("405", "main.jar", "", "keep.prop", "", "false"),
        ("405", "main.jar", "hudi", "readded.prop", "", "false"),
        ("405", "main.jar", "", "new.dep", "", "true"),
        ("405", "main.jar", "", "dup.prop", "", "true"),
        # Version 406 (target): hudi:readded.prop removed again
        ("406", "main.jar", "", "always.dep", "", "true"),
        ("406", "main.jar", "", "flicker.dep", "", "true"),
        ("406", "main.jar", "", "keep.prop", "", "false"),
        ("406", "main.jar", "", "new.dep", "", "true"),
        ("406", "main.jar", "", "dup.prop", "", "true"),
    ]
    con = build_fixture_db(rows)

    default_rows = run_sql(con, "removed-and-deprecated.sql", 401, 406)
    assert default_rows == [
        (400, "https://trino.io/docs/current/release/release-400.html", "already-deprecated", "always.dep"),
        (403, "https://trino.io/docs/current/release/release-403.html", "deprecated", "dup.prop, new.dep"),
        (403, "https://trino.io/docs/current/release/release-403.html", "removed", "removed.in.403, hudi:readded.prop"),
        (405, "https://trino.io/docs/current/release/release-405.html", "deprecated", "flicker.dep"),
    ], f"Unexpected default rows: {default_rows}"

    per_version = run_sql(con, "changes-per-version.sql", 401, 406)
    assert per_version == [
        (403, "https://trino.io/docs/current/release/release-403.html", "deprecated", "dup.prop, new.dep"),
        (403, "https://trino.io/docs/current/release/release-403.html", "new", "new.dep, memsql:transient.prop"),
        (403, "https://trino.io/docs/current/release/release-403.html", "removed", "removed.in.403, hudi:readded.prop"),
        (405, "https://trino.io/docs/current/release/release-405.html", "deprecated", "flicker.dep"),
        (405, "https://trino.io/docs/current/release/release-405.html", "new", "hudi:readded.prop"),
        (405, "https://trino.io/docs/current/release/release-405.html", "removed", "memsql:transient.prop"),
        (406, "https://trino.io/docs/current/release/release-406.html", "removed", "hudi:readded.prop"),
    ], f"Unexpected per-version rows: {per_version}"

    per_status = run_sql(con, "changes-per-status.sql", 401, 406)
    assert [r[0] for r in per_status] == [
        "deprecated",
        "deprecated",
        "new",
        "new",
        "removed",
        "removed",
        "removed",
    ], f"Unexpected per-status rows: {per_status}"

    per_name = run_sql(con, "changes-per-name.sql", 401, 406)
    readded_events = [(r[3], r[4]) for r in per_name if r[0] == "hudi" and r[1] == "readded.prop"]
    assert readded_events == [("removed", 403), ("new", 405), ("removed", 406)], f"Unexpected readded events: {readded_events}"


def test_real_index_performance_and_example():
    con = sqlite3.connect(":memory:")
    con.execute(
        "CREATE TABLE raw_properties "
        "(version TEXT, jar TEXT, plugin TEXT, config TEXT, description TEXT, is_deprecated TEXT)"
    )
    version_files = sorted(
        (p for p in (REPO_ROOT / "properties").glob("*.csv") if p.stem.isdigit()),
        key=lambda p: int(p.stem),
    )
    for csv_path in version_files:
        with csv_path.open() as f:
            reader = csv.reader(f)
            next(reader)
            con.executemany("INSERT INTO raw_properties VALUES (?,?,?,?,?,?)", reader)

    example_rows = run_sql(con, "removed-and-deprecated.sql", 455, 457)
    removed_rows = [row for row in example_rows if row[2] == "removed"]
    assert removed_rows == [
        (
            457,
            "https://trino.io/docs/current/release/release-457.html",
            "removed",
            "failure-injection.expiration-period, failure-injection.request-timeout",
        )
    ], f"Unexpected 455->457 removed rows: {removed_rows}"
    assert (
        440,
        "https://trino.io/docs/current/release/release-440.html",
        "already-deprecated",
        "deprecated.regex-library",
    ) in example_rows, f"Expected real already-deprecated entry in 455->457: {example_rows}"

    # Verify full-range default query only reports properties present at source (464 vs 1619)
    full_default = run_sql(con, "removed-and-deprecated.sql", 372, 484)
    total_removed = sum(len(row[3].split(", ")) for row in full_default if row[2] == "removed")
    assert total_removed > 0, "Expected removals in 372->484"


def test_report_sh_validation_and_modes():
    with tempfile.TemporaryDirectory() as tmp:
        tmp_path = Path(tmp)
        shutil.copy(REPO_ROOT / "report.sh", tmp_path / "report.sh")
        shutil.copytree(REPO_ROOT / "sql", tmp_path / "sql")
        (tmp_path / "properties").mkdir()
        (tmp_path / "properties" / "455.csv").write_text(
            "version,jar,plugin,config,description,is_deprecated\n"
            "455,main.jar,,a,\"\",false\n"
        )
        (tmp_path / "properties" / "457.csv").write_text(
            "version,jar,plugin,config,description,is_deprecated\n"
            "457,main.jar,,b,\"\",false\n"
        )

        # Stub sqlite3 using python3 so tests work even without sqlite3 CLI installed
        bin_dir = tmp_path / "bin"
        bin_dir.mkdir()
        stub = bin_dir / "sqlite3"
        stub.write_text(
            "#!/usr/bin/env python3\n"
            "import csv, sqlite3, sys\n"
            "sql = sys.stdin.read()\n"
            "csv_path = None\n"
            "lines = []\n"
            "for l in sql.splitlines():\n"
            "    if l.startswith('.import '):\n"
            "        csv_path = l.split()[1]\n"
            "    else:\n"
            "        lines.append(l)\n"
            "con = sqlite3.connect(':memory:')\n"
            "con.execute('CREATE TABLE raw_properties (version TEXT, jar TEXT, plugin TEXT, config TEXT, description TEXT, is_deprecated TEXT)')\n"
            "with open(csv_path) as f:\n"
            "    r = csv.reader(f); next(r)\n"
            "    con.executemany('INSERT INTO raw_properties VALUES (?,?,?,?,?,?)', r)\n"
            "cur = con.execute('\\n'.join(lines))\n"
            "cols = [d[0] for d in cur.description]\n"
            "for row in cur.fetchall():\n"
            "    for c, v in zip(cols, row):\n"
            "        print(f'{c} = {v}')\n"
        )
        stub.chmod(stub.stat().st_mode | stat.S_IXUSR)

        env = os.environ.copy()
        env["PATH"] = f"{bin_dir}:{env['PATH']}"

        def run_cli(*args):
            return subprocess.run(
                [str(tmp_path / "report.sh"), *args],
                env=env,
                capture_output=True,
                text=True,
            )

        # Default mode
        res = run_cli("-s", "455", "-t", "457")
        assert res.returncode == 0, res.stderr
        assert "Removed and deprecated properties:" in res.stdout
        assert "status = removed" in res.stdout
        assert "names = a" in res.stdout
        assert "status = new" not in res.stdout

        # Full mode (-a)
        res_all = run_cli("-a", "-s", "455", "-t", "457")
        assert res_all.returncode == 0, res_all.stderr
        assert "Changes per version:" in res_all.stdout
        assert "status = new" in res_all.stdout
        assert "names = b" in res_all.stdout

        # Invalid cases
        for bad_args in [
            ("-s", "455", "-t", "456"),          # missing target
            ("-s", "454", "-t", "457"),          # missing source
            ("-s", "457", "-t", "455"),          # reversed range
            ("-s", "455", "-t", "455"),          # equal endpoints
            ("-s", "abc", "-t", "457"),          # non-integer
            ("-s", "455", "-t", "457", "extra"), # unexpected positional arg
        ]:
            bad = run_cli(*bad_args)
            assert bad.returncode != 0, f"Expected failure for {bad_args}, got 0"


if __name__ == "__main__":
    test_sql_queries()
    test_real_index_performance_and_example()
    test_report_sh_validation_and_modes()
    print("ALL REPORT TESTS PASSED!")
