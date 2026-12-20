from pathlib import Path
import os
import random
import struct
import subprocess
import tempfile


def encode(values):
    return b"".join(struct.pack(">q", value) for value in values)


def fibonacci_plan(runs):
    left, right, phases = 1, 0, 0
    while left + right < runs:
        left, right = left + right, left
        phases += 1
    return (left + right - runs if runs else 0), phases


def test(project, work):
    classes = work / "classes"
    subprocess.run(
        ["javac", "--release", "17", "-Xlint:all", "-d", str(classes),
         str(project / "ExternalSort.java"), str(project / "DataTool.java")],
        check=True,
    )
    command = ["java", "-Xmx32m", "-cp", str(classes), "ExternalSort"]
    source, result, scratch = work / "input.bin", work / "output.bin", work / "scratch"
    scratch.mkdir()
    random_source = random.Random(2026)

    cases = [
        ([], 3, 1),
        ([0], 3, 1),
        ([7, -3, 5, 5, 0, -3, 2, 1, 4], 2, 1),
        ([2**63 - 1, -2**63, 1, -1, 0, -2**63, 2**63 - 1], 2, 1),
        (list(range(1024, -1, -1)), 129, 1),
        (list(range(-513, 514)), 128, 1),
        ([41] * 1027, 127, 1),
        ([random_source.randrange(-10, 11) for _ in range(3119)], 253, 4),
    ]
    for count in range(1, 65):
        values = [random_source.randint(-100, 100) for _ in range(count)]
        cases.append((values, 1, 1))

    for values, chunk, buffer_kib in cases:
        source.write_bytes(encode(values))
        result.write_bytes(b"old output")
        args = map(str, (source, result, chunk, buffer_kib, scratch))
        process = subprocess.run(command + list(args), capture_output=True, check=True, text=True)
        assert not list(scratch.iterdir())
        assert not list(work.glob(".sort-*.part"))
        assert source.read_bytes() == encode(values)
        assert result.read_bytes() == encode(sorted(values)), (len(values), chunk)
        metrics = dict(field.split("=") for field in process.stdout.split())
        runs = (len(values) + chunk - 1) // chunk
        dummy, phases = fibonacci_plan(runs)
        for key, expected in [("records", len(values)), ("runs", runs),
                              ("dummy", dummy), ("phases", phases)]:
            assert int(metrics[key]) == expected, (key, metrics, expected)

    source.write_bytes(b"invalid")
    result.write_bytes(b"old output")
    alias = work / "alias.bin"
    os.link(source, alias)
    errors = [
        (source, result, 1, 1, scratch),
        (source, source, 1, 1, scratch),
        (source, alias, 1, 1, scratch),
        (source, result, 0, 1, scratch),
        (source, result, 1, 0, scratch),
        (work / "absent", result, 5, 1, scratch),
    ]
    for args in errors:
        process = subprocess.run(command + list(map(str, args)), capture_output=True, text=True)
        assert process.returncode == 1 and process.stderr.startswith("Error:"), process
        assert source.read_bytes() == b"invalid"
        assert result.read_bytes() == b"old output"

    source.write_bytes(encode([2, 0]))
    args = map(str, (source, result, 1, 1, work / "absent-dir"))
    process = subprocess.run(command + list(args), capture_output=True, text=True)
    assert process.returncode == 1 and result.read_bytes() == b"old output"
    assert not list(work.glob(".sort-*.part")) and not list(scratch.iterdir())
    print(f"OK successes={len(cases)} expected_errors={len(errors) + 1}")


if __name__ == "__main__":
    with tempfile.TemporaryDirectory() as work:
        test(Path(__file__).resolve().parent, Path(work))
