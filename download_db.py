#!/usr/bin/env python3
"""
download_db.py

Utility script to download the SQLite database and call voice recordings
from an Android device running 'Android Services' (com.example.call_logger)
via ADB.

Features:
- Pulls call_log_keeper.db and SQLite WAL files (-wal, -shm)
- Displays table summary and stats (total, incoming, outgoing, missed, audio attached)
- Pretty-prints recent call records
- Optional: --csv to export records to call_records.csv
- Optional: --pull-audio to download all recorded voice audio files
"""

import os
import sys
import subprocess
import sqlite3
import argparse
from datetime import datetime

PACKAGE = "com.example.call_logger"
DB_NAME = "call_log_keeper.db"
DEST_DB = "call_log_keeper.db"
REMOTE_AUDIO_DIR = f"/sdcard/Android/data/{PACKAGE}/files/recordings"
LOCAL_AUDIO_DIR = "recordings"


def run_cmd(cmd, check=True):
    try:
        res = subprocess.run(cmd, shell=True, capture_output=True, text=True, check=check)
        return res.stdout.strip(), res.stderr.strip(), res.returncode
    except subprocess.CalledProcessError as e:
        return e.stdout.strip() if e.stdout else "", e.stderr.strip() if e.stderr else str(e), e.returncode


def check_adb_devices():
    print("🔄 Checking for connected Android devices via ADB...")
    stdout, stderr, code = run_cmd("adb devices")
    lines = [line.strip() for line in stdout.splitlines() if line.strip()]
    devices = [line for line in lines[1:] if line.endswith("device")]

    if not devices:
        print("❌ Error: No Android device detected via ADB.")
        print("👉 Please connect your mobile phone via USB (with USB Debugging enabled)")
        print("   or wireless ADB: adb connect <phone_ip>:5555")
        sys.exit(1)

    print(f"✅ Found {len(devices)} connected device(s):")
    for d in devices:
        print(f"   • {d}")


def download_database():
    print(f"\n🔄 Checking database '{DB_NAME}' in app '{PACKAGE}'...")

    # Check if database exists on device
    stdout, stderr, code = run_cmd(f"adb shell \"run-as {PACKAGE} ls /data/data/{PACKAGE}/databases/{DB_NAME}\"", check=False)
    if "No such file" in stdout or "No such file" in stderr or not stdout:
        print(f"❌ Error: Database '{DB_NAME}' not found on device.")
        print("👉 Please launch 'Android Services' on your device to ensure database is created.")
        sys.exit(1)

    print("📥 Pulling SQLite database from device...")
    # Pull main database file
    cmd = f"adb exec-out \"run-as {PACKAGE} cat /data/data/{PACKAGE}/databases/{DB_NAME}\" > \"{DEST_DB}\""
    run_cmd(cmd)

    # Pull WAL and SHM files if present
    for suffix in ["-wal", "-shm"]:
        target_file = f"{DEST_DB}{suffix}"
        cmd_wal = f"adb exec-out \"run-as {PACKAGE} cat /data/data/{PACKAGE}/databases/{DB_NAME}{suffix}\" > \"{target_file}\""
        run_cmd(cmd_wal, check=False)
        if os.path.exists(target_file) and os.path.getsize(target_file) == 0:
            os.remove(target_file)

    if os.path.exists(DEST_DB) and os.path.getsize(DEST_DB) > 0:
        size_kb = os.path.getsize(DEST_DB) / 1024.0
        print(f"✅ Successfully downloaded: {DEST_DB} ({size_kb:.2f} KB)")
    else:
        print(f"❌ Error: Failed to download database file.")
        sys.exit(1)


def pull_recordings():
    print(f"\n🎵 Checking for voice recordings in '{REMOTE_AUDIO_DIR}'...")
    stdout, stderr, code = run_cmd(f"adb shell ls \"{REMOTE_AUDIO_DIR}\"", check=False)
    if not stdout or "No such file" in stdout or "No such file" in stderr:
        print("ℹ️ No audio recordings folder found on device.")
        return

    files = [f.strip() for f in stdout.splitlines() if f.strip() and not f.startswith("ls:")]
    if not files:
        print("ℹ️ No audio files currently in recordings directory.")
        return

    os.makedirs(LOCAL_AUDIO_DIR, exist_ok=True)
    print(f"📥 Pulling {len(files)} audio recording(s) into ./{LOCAL_AUDIO_DIR}/...")
    run_cmd(f"adb pull \"{REMOTE_AUDIO_DIR}/.\" \"{LOCAL_AUDIO_DIR}/\"", check=False)
    print(f"✅ Audio files downloaded to ./{LOCAL_AUDIO_DIR}/")


def display_database_stats(limit=10, export_csv=False):
    if not os.path.exists(DEST_DB):
        return

    conn = sqlite3.connect(DEST_DB)
    cursor = conn.cursor()

    # Verify call_records table
    cursor.execute("SELECT name FROM sqlite_master WHERE type='table' AND name='call_records'")
    if not cursor.fetchone():
        print("⚠️ 'call_records' table does not exist in the database yet.")
        conn.close()
        return

    cursor.execute("SELECT COUNT(*) FROM call_records")
    total = cursor.fetchone()[0]

    cursor.execute("SELECT COUNT(*) FROM call_records WHERE type = 1")
    incoming = cursor.fetchone()[0]

    cursor.execute("SELECT COUNT(*) FROM call_records WHERE type = 2")
    outgoing = cursor.fetchone()[0]

    cursor.execute("SELECT COUNT(*) FROM call_records WHERE type = 3")
    missed = cursor.fetchone()[0]

    cursor.execute("SELECT COUNT(*) FROM call_records WHERE audio_path IS NOT NULL AND audio_path != ''")
    with_audio = cursor.fetchone()[0]

    print("\n" + "=" * 55)
    print("📊 CALL LOG DATABASE STATISTICS")
    print("=" * 55)
    print(f"  • Total Call Records:        {total}")
    print(f"  • Incoming Calls:            {incoming}")
    print(f"  • Outgoing Calls:            {outgoing}")
    print(f"  • Missed Calls:              {missed}")
    print(f"  • Calls with Audio Attached: {with_audio}")
    print("=" * 55)

    if total == 0:
        print("ℹ️ Database is empty. Place a call or tap 'Sync' in the app to populate records.")
        conn.close()
        return

    # Fetch recent call records
    cursor.execute("""
        SELECT id, number, name, type, duration, date, audio_path 
        FROM call_records 
        ORDER BY date DESC 
        LIMIT ?
    """, (limit,))
    rows = cursor.fetchall()

    print(f"\n📞 Recent {len(rows)} Call Record(s):")
    print("-" * 105)
    header = f"{'ID':<5} | {'Number':<16} | {'Contact Name':<18} | {'Type':<10} | {'Duration':<9} | {'Date & Time':<19} | {'Audio'}"
    print(header)
    print("-" * 105)

    type_map = {1: "INCOMING", 2: "OUTGOING", 3: "MISSED", 5: "REJECTED"}

    for row in rows:
        cid, num, name, ctype, dur, timestamp, audio = row
        dt_str = datetime.fromtimestamp(timestamp / 1000.0).strftime('%Y-%m-%d %H:%M:%S') if timestamp else "-"
        type_str = type_map.get(ctype, f"TYPE_{ctype}")
        name_str = (name or "-")[:17]
        dur_str = f"{dur}s"
        has_audio = "YES 🎵" if (audio and audio.strip()) else "NO"
        print(f"{cid:<5} | {num:<16} | {name_str:<18} | {type_str:<10} | {dur_str:<9} | {dt_str:<19} | {has_audio}")

    print("-" * 105)

    if export_csv:
        import csv
        csv_file = "call_records_export.csv"
        cursor.execute("SELECT id, number, name, type, duration, date, audio_path FROM call_records ORDER BY date DESC")
        all_rows = cursor.fetchall()
        with open(csv_file, "w", newline="", encoding="utf-8") as f:
            writer = csv.writer(f)
            writer.writerow(["ID", "Phone Number", "Contact Name", "Call Type", "Duration (s)", "Timestamp", "Date Time", "Audio Path"])
            for r in all_rows:
                cid, num, name, ctype, dur, ts, apath = r
                dstr = datetime.fromtimestamp(ts / 1000.0).strftime('%Y-%m-%d %H:%M:%S') if ts else ""
                writer.writerow([cid, num, name or "", type_map.get(ctype, str(ctype)), dur, ts, dstr, apath or ""])
        print(f"\n📁 Successfully exported {len(all_rows)} records to: ./{csv_file}")

    conn.close()


def main():
    parser = argparse.ArgumentParser(description="Download SQLite database and audio recordings from Android Services app.")
    parser.add_argument("--csv", action="store_true", help="Export call records to call_records_export.csv")
    parser.add_argument("--audio", action="store_true", help="Also pull all audio recordings to ./recordings/")
    parser.add_argument("--limit", type=int, default=10, help="Number of recent records to display (default: 10)")
    args = parser.parse_args()

    check_adb_devices()
    download_database()

    if args.audio:
        pull_recordings()

    display_database_stats(limit=args.limit, export_csv=args.csv)


if __name__ == "__main__":
    main()
