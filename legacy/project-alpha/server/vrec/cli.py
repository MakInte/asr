"""Command line: vrec serve | cert | process | enroll | speakers | setup | fetch | fetch-schedule"""

import argparse
import sys
from pathlib import Path

from . import audio, config, models


def main() -> None:
    parser = argparse.ArgumentParser(prog="vrec", description=__doc__)
    parser.add_argument("--config", type=Path, help="config file (default: config.toml)")
    sub = parser.add_subparsers(dest="command", required=True)

    sub.add_parser("setup", help="download the speech models")
    sub.add_parser("serve", help="receive uploads from the recorder (HTTPS) and process them")
    sub.add_parser("cert", help="show the receiver's HTTPS certificate and the firmware line that pins it")

    p = sub.add_parser("process", help="split and label existing audio files")
    p.add_argument("files", nargs="+", type=Path)

    p = sub.add_parser("enroll", help="teach it a person's voice from a clip of only them talking")
    p.add_argument("name")
    p.add_argument("files", nargs="+", type=Path)

    p = sub.add_parser("speakers", help="list, rename or remove known voices")
    p.add_argument("action", nargs="?", choices=["list", "rename", "remove"], default="list")
    p.add_argument("names", nargs="*")

    p = sub.add_parser("fetch", help="download new recordings from Google Drive, one folder per day (device time zone)")
    p.add_argument("--day", help="only this day (YYYY-MM-DD)")
    p.add_argument("--today", action="store_true", help="also fetch today's (unfinished) day")
    p.add_argument("--login", action="store_true", help="sign in to Google Drive again")

    p = sub.add_parser("transcribe", help="turn downloaded recordings into transcribed conversations")
    p.add_argument("--day", help="only this day (YYYY-MM-DD)")
    p.add_argument("--today", action="store_true", help="also do today's (unfinished) day")
    p.add_argument("--force", action="store_true", help="redo conversations already transcribed")

    p = sub.add_parser("gps-map", help="turn GPS logs into KML, GPX, GeoJSON and a web map")
    p.add_argument("--day", help="only this day (YYYY-MM-DD)")

    p = sub.add_parser("translate", help="English translation, summary and amounts for transcribed conversations")
    p.add_argument("--day", help="only this day (YYYY-MM-DD)")
    p.add_argument("--force", action="store_true", help="redo conversations already translated")
    p.add_argument("--recheck", action="store_true",
                   help="only re-check amounts and rewrite summary.md (no model needed)")

    sub.add_parser("daily", help="fetch, transcribe, translate: what the daily schedule runs")

    p = sub.add_parser("fetch-schedule", help="run `vrec fetch` daily just after midnight (device time zone)")
    p.add_argument("action", nargs="?", choices=["install", "remove", "status"], default="status")

    args = parser.parse_args()
    cfg = config.load(args.config)
    from . import localtime
    localtime.init(cfg)
    # Show progress immediately even when output goes to a log file.
    sys.stdout.reconfigure(line_buffering=True)

    if args.command == "cert":
        from . import tls
        print(tls.describe(tls.ensure_identity(cfg.tls_dir)))
        return
    if args.command == "fetch":
        from . import drive
        drive.fetch(cfg, day=args.day, include_today=args.today, login=args.login)
        return
    if args.command in ("transcribe", "daily"):
        from . import transcribe
        if args.command == "daily":
            from . import drive
            try:
                drive.fetch(cfg)
            except (SystemExit, Exception) as e:  # still transcribe what's already here
                print(f"Download skipped: {e!r}")
            from . import gpsmap
            gpsmap.make_maps(cfg)
            transcribe.transcribe(cfg)
            from . import understand
            try:
                understand.understand(cfg)
            except Exception as e:  # LM Studio missing or busy: tomorrow's run catches up
                print(f"Translation skipped: {e}")
        else:
            transcribe.transcribe(cfg, day=args.day, force=args.force, include_today=args.today)
        return
    if args.command == "gps-map":
        from . import gpsmap
        gpsmap.make_maps(cfg, day=args.day)
        return
    if args.command == "translate":
        from . import understand
        if args.recheck:
            root = cfg.conversations_dir
            for f in sorted(root.glob(f"{args.day or '20??-??-??'}/*/summary.json")):
                understand.recheck(f.parent)
            understand._combined_amounts(root)
        else:
            understand.understand(cfg, day=args.day, force=args.force)
        return
    if args.command == "fetch-schedule":
        from . import drive
        drive.schedule(args.action)
        return

    if args.command == "setup":
        models.ensure(cfg.models_dir)
        print(f"Models ready in {cfg.models_dir}")
        return

    if args.command == "speakers":
        from .speakers import SpeakerRegistry
        registry = SpeakerRegistry(cfg.speakers_file)
        if args.action == "rename" and len(args.names) == 2:
            registry.rename(*args.names)
            print(f"Renamed {args.names[0]} -> {args.names[1]}")
        elif args.action == "remove" and len(args.names) == 1:
            registry.remove(args.names[0])
            print(f"Removed {args.names[0]}")
        elif args.action == "list":
            for name, count, enrolled in registry.list():
                print(f"{name:20} heard in {count} recording(s){'  [enrolled]' if enrolled else ''}")
        else:
            sys.exit("usage: vrec speakers [list | rename OLD NEW | remove NAME]")
        return

    from .pipeline import Pipeline
    pipeline = Pipeline(cfg)

    if args.command == "process":
        for f in args.files:
            pipeline.process(f)
    elif args.command == "enroll":
        import numpy as np
        samples = np.concatenate([audio.load(f) for f in args.files])
        merged = pipeline.speakers.enroll(args.name, pipeline.embed(samples), cfg.match_threshold)
        print(f"Enrolled {args.name} from {len(samples) / audio.SAMPLE_RATE:.0f}s of audio")
        if merged:
            print(f"{merged} sounds like {args.name}, so it was renamed (old clips keep the old name)")
    elif args.command == "serve":
        from .receiver import Receiver
        Receiver(cfg, pipeline).serve()


if __name__ == "__main__":
    main()
