"""Time only tag scanning. RSS and Mach-O sizes apply to these standalone processes."""
from pathlib import Path
import json
import os
import random
import re
import statistics
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parent
os.environ["MACOSX_DEPLOYMENT_TARGET"] = "14.0"
commands = {
    "Swift": ["swiftc", "-Osize", "-whole-module-optimization", ROOT / "Scan.swift"],
    "C++": ["clang++", "-std=c++20", "-Oz", "-flto", "-Wl,-dead_strip", ROOT / "scan.cpp"],
    "Rust": ["rustc", "-Copt-level=z", "-Clto", "-Cpanic=abort", "-Cstrip=symbols", ROOT / "scan.rs"],
}
randomizer = random.Random(31)
with tempfile.TemporaryDirectory() as d:
    os.chdir(d)
    for name, command in commands.items():
        subprocess.run(command + ["-o",name],check=True)
        subprocess.run(["strip","-x",name],check=True)
        subprocess.run(["codesign","--force","-s","-",name],check=True)
    count, loops = 4096, 4096
    with open("sample.flv","wb") as fp:
        fp.write(b"FLV\x01\x05\0\0\0\x09\0\0\0\0")
        for i in range(count):
            audio = i % 3 == 0
            n = randomizer.randint(96,384) if audio else randomizer.randint(256,6000)
            t = (i * 10 + 0x00ffffff - 12000) & 0xffffffff
            fp.write(bytes([8 if audio else 9]) + n.to_bytes(3,"big") + (t & 0xffffff).to_bytes(3,"big"))
            fp.write(bytes([t>>24,0,0,0,0xaf if audio else (0x17 if i % 101 == 0 else 0x27)]))
            fp.write(bytes(n-1) + (n+11).to_bytes(4,"big"))
        fp.write(b"\x09\xff\xff\xff" + bytes(17))
    samples = {name:[] for name in commands}
    checksums = set()
    for iteration in range(10):
        order = list(commands)
        randomizer.shuffle(order)
        for name in order:
            result = subprocess.run(["/usr/bin/time","-l","./"+name,"sample.flv",str(loops)],
                                    capture_output=True,text=True,check=True)
            checksum, nanos = map(int,result.stdout.split())
            checksums.add(checksum)
            rss = int(re.search(r"(\d+)\s+maximum resident set size",result.stderr).group(1))
            if iteration:
                samples[name].append((nanos/(count*loops),rss))
    if len(checksums) != 1:
        raise RuntimeError("checksum mismatch")
    print(json.dumps({"checksum":str(checksums.pop()),"input_bytes":os.stat("sample.flv").st_size,
        "tag_count":count,"passes":loops,"samples":9,"results":{name:{
        "median_ns_per_tag":round(statistics.median(x for x,_ in runs),3),
        "median_rss":statistics.median(y for _,y in runs),"binary_bytes":os.stat(name).st_size,
        "ns_per_tag":[round(x,3) for x,_ in runs]} for name,runs in samples.items()}},indent=2))
