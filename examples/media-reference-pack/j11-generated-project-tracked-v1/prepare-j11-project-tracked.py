#!/usr/bin/env python3
"""Reproduce or verify the CC0 J-11 project-bound video derivative."""
import argparse
import hashlib
import json
import pathlib
import subprocess
import tempfile

ROOT = pathlib.Path(__file__).resolve().parent


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--verify", action="store_true")
    parser.add_argument("--ffmpeg", default="/usr/bin/ffmpeg")
    parser.add_argument("--ffprobe", default="/usr/bin/ffprobe")
    args = parser.parse_args()
    manifest = json.loads((ROOT / "manifest.json").read_text())
    source = (ROOT / manifest["source"]["path"]).resolve()
    output = ROOT / manifest["output"]["path"]
    if digest(source) != manifest["source"]["sha256"]:
        raise SystemExit("Source digest mismatch")
    if not args.verify:
        if digest(pathlib.Path(args.ffmpeg)) != manifest["derivation"]["binarySha256"]:
            raise SystemExit("Pinned FFmpeg required for reproduction")
        with tempfile.TemporaryDirectory() as tmp:
            candidate = pathlib.Path(tmp) / "output.mp4"
            subprocess.run([args.ffmpeg, "-nostdin", "-v", "error", "-i", str(source), "-map", "0:v:0",
                            "-map_metadata", "-1", "-c:v", "copy", "-an", "-fflags", "+bitexact",
                            "-metadata", "title=Ghatana Media J-11 project tracked region",
                            "-movflags", "+faststart", str(candidate)], check=True)
            if digest(candidate) != manifest["output"]["sha256"]:
                raise SystemExit("Reproduced output digest mismatch")
            output.parent.mkdir(parents=True, exist_ok=True)
            output.write_bytes(candidate.read_bytes())
    if digest(output) != manifest["output"]["sha256"] or output.stat().st_size != manifest["output"]["sizeBytes"]:
        raise SystemExit("Output identity mismatch")

    def probe(path):
        return json.loads(subprocess.check_output([args.ffprobe, "-v", "error", "-select_streams", "v:0", "-show_entries",
            "stream=codec_type,codec_name,pix_fmt,width,height,time_base:frame=pts", "-of", "json", str(path)]))

    original, derived = probe(source), probe(output)
    stream_types = json.loads(subprocess.check_output([args.ffprobe, "-v", "error",
        "-show_entries", "stream=codec_type", "-of", "json", str(output)]))["streams"]
    if [stream["codec_type"] for stream in stream_types] != ["video"]:
        raise SystemExit("Output must contain only video")
    if original["streams"][0] != derived["streams"][0] or original["frames"] != derived["frames"]:
        raise SystemExit("Video geometry or presentation timestamps changed")

    def decoded_hash(path):
        return subprocess.check_output([args.ffmpeg, "-nostdin", "-v", "error", "-i", str(path),
            "-map", "0:v:0", "-f", "framemd5", "-"])

    if decoded_hash(source) != decoded_hash(output):
        raise SystemExit("Decoded video changed")
    print("Verified exact video frames and timestamps")


if __name__ == "__main__":
    main()
