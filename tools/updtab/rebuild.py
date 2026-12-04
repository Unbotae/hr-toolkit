"""Recompile the distributed native runner with JDK 8, preserving bundled drivers."""
import gzip
import io
import os
from pathlib import Path
import subprocess
import tarfile
import tempfile
import zipfile

source_dir = Path(__file__).resolve().parent
archive = source_dir.parents[1] / "backend/src/main/resources/embedded/updtab-runner-runtime.tar.gz"
javac = Path(os.environ["JAVA_HOME"]) / "bin" / ("javac.exe" if os.name == "nt" else "javac")
with tempfile.TemporaryDirectory(dir=archive.parent) as temporary:
    work = Path(temporary)
    output = work / "runtime.tar.gz"
    with tarfile.open(archive) as old:
        yaml = work / "snakeyaml.jar"
        yaml.write_bytes(old.extractfile("./lib/snakeyaml-2.3.jar").read())
        subprocess.run([str(javac), "-encoding", "UTF-8", "-source", "8", "-target", "8",
                        "-cp", str(yaml), "-d", str(work), str(source_dir / "UpdTabRunner.java")], check=True)
        jarname = "./app/updtab-runner.jar"
        jar = io.BytesIO()
        with zipfile.ZipFile(io.BytesIO(old.extractfile(jarname).read())) as before, zipfile.ZipFile(jar, "w") as new:
            for item in before.infolist():
                data = ((work / item.filename).read_bytes() if item.filename.endswith(".class")
                        else before.read(item))
                new.writestr(item, data)
        with output.open("wb") as stream, gzip.GzipFile(filename="", mode="wb", fileobj=stream, mtime=0) as compressed:
            with tarfile.open(fileobj=compressed, mode="w", format=tarfile.GNU_FORMAT) as rebuilt:
                for member in old:
                    contents = old.extractfile(member) if member.isfile() else None
                    if member.name == jarname:
                        member.size = len(jar.getvalue())
                        contents = io.BytesIO(jar.getvalue())
                    rebuilt.addfile(member, contents)
    output.replace(archive)

