"""Regenerate v1.8 test data solely from synthetic payloads and the two JSON files."""
from hashlib import sha1
from pathlib import Path
from zipfile import ZipFile, ZipInfo

root = Path(__file__).resolve().parent
cache = root / "torrents/L/Late/Season 1"
cache.mkdir(parents=True, exist_ok=True)


def torrent(name):
    payload = name.encode("ascii")
    filename = payload + b".mkv"
    info = b"d6:lengthi%de4:name%d:" % (len(payload), len(filename))
    info += filename + b"12:piece lengthi16384e6:pieces20:" + sha1(payload).digest() + b"e"
    tracker = b"http://fixture.invalid/announce"
    data = b"d8:announce%d:" % len(tracker) + tracker + b"4:info" + info + b"e"
    digest = sha1(info).hexdigest()
    (cache if name == "late09" else root).joinpath(digest + ".torrent").write_bytes(data)
    return digest


primary = torrent("orbit28")
feeds = {
    "main": [("Orbit - 28", primary), ("Orbit - 39.5", torrent("orbit39.5"))],
    "mirror": [("Orbit - 01", primary)],
    "alternate": [("Orbit - 01", torrent("alt01"))],
    "ova": [("Orbit Special OVA", torrent("special"))],
    "late": [("Late - 09", torrent("late09"))],
}
for source, entries in feeds.items():
    xml = ['<rss version="2.0"><channel>']
    for title, digest in entries:
        xml.append(f'  <item><title>{title}</title><guid>{digest}</guid>'
                   f'<enclosure url="http://fixture.invalid/{source}/{digest}.torrent" '
                   f'type="application/x-bittorrent"/></item>')
    xml.append("</channel></rss>")
    (root / f"{source}.xml").write_text("\n".join(xml) + "\n", encoding="utf-8")

markers = [cache / f"S01E{episode:02}.episode" for episode in (7, 9)]
for marker in markers:
    marker.write_bytes(b"")
with ZipFile(root / "backup.zip", "w") as backup:
    for path in [root / "config.v2.json", root / "ani.v2.json", *markers, cache / (feeds["late"][0][1] + ".torrent")]:
        backup.writestr(ZipInfo(path.relative_to(root).as_posix()), path.read_bytes())
