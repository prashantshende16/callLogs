#!/bin/bash

# Configuration for AccessControl / Android Services app
PACKAGE="com.example.call_logger"
DB_NAME="call_log_keeper.db"
DEST_DIR="."
DEST_DB="$DEST_DIR/$DB_NAME"

echo "🔄 Checking for connected Android devices..."
adb devices

# Check if any device is connected
DEVICE_COUNT=$(adb devices | grep -v "List of devices" | grep "device$" | wc -l)
if [ "$DEVICE_COUNT" -eq 0 ]; then
  echo "❌ Error: No Android device detected via adb."
  echo "👉 Please connect your mobile phone via USB (with USB Debugging enabled)"
  echo "   or connect via wireless adb: adb connect <phone_ip>:5555"
  exit 1
fi

echo "🔄 Attempting to fetch database '$DB_NAME' from app '$PACKAGE'..."

# Check if database exists before fetching
DB_EXISTS=$(adb shell "run-as $PACKAGE ls /data/data/$PACKAGE/databases/$DB_NAME" 2>/dev/null)
if [ -z "$DB_EXISTS" ] || [[ "$DB_EXISTS" == *"No such file"* ]]; then
  echo "❌ Error: Database '$DB_NAME' does not exist yet on the device."
  echo "👉 Please open the app 'Android Services' on your device first to initialize the database."
  exit 1
fi

# Pull the primary SQLite database file
echo "📥 Pulling database from device to local directory..."
adb exec-out "run-as $PACKAGE cat /data/data/$PACKAGE/databases/$DB_NAME" > "$DEST_DB"

# Also pull -wal and -shm files if present (essential for SQLite Write-Ahead Logging mode)
adb exec-out "run-as $PACKAGE cat /data/data/$PACKAGE/databases/${DB_NAME}-wal" > "${DEST_DB}-wal" 2>/dev/null
if [ ! -s "${DEST_DB}-wal" ]; then
  rm -f "${DEST_DB}-wal"
fi

adb exec-out "run-as $PACKAGE cat /data/data/$PACKAGE/databases/${DB_NAME}-shm" > "${DEST_DB}-shm" 2>/dev/null
if [ ! -s "${DEST_DB}-shm" ]; then
  rm -f "${DEST_DB}-shm"
fi

if [ $? -eq 0 ] && [ -s "$DEST_DB" ]; then
  echo "✅ Success! Database downloaded to: $DEST_DB"
  echo "📊 File details:"
  ls -lh "$DEST_DB"*
  file "$DEST_DB"

  # If sqlite3 command line tool is installed, display summary stats
  if command -v sqlite3 &>/dev/null; then
    echo ""
    echo "============================================="
    echo "📋 CALL LOG DATABASE SUMMARY"
    echo "============================================="
    sqlite3 "$DEST_DB" "SELECT 'Total Records:       ' || count(*) FROM call_records;" 2>/dev/null
    sqlite3 "$DEST_DB" "SELECT 'Incoming Calls:      ' || count(*) FROM call_records WHERE type = 1;" 2>/dev/null
    sqlite3 "$DEST_DB" "SELECT 'Outgoing Calls:      ' || count(*) FROM call_records WHERE type = 2;" 2>/dev/null
    sqlite3 "$DEST_DB" "SELECT 'Missed Calls:        ' || count(*) FROM call_records WHERE type = 3;" 2>/dev/null
    sqlite3 "$DEST_DB" "SELECT 'Recordings Attached: ' || count(*) FROM call_records WHERE audio_path IS NOT NULL AND audio_path != '';" 2>/dev/null
    echo "============================================="
    echo "📞 Recent Call Records:"
    sqlite3 -header -column "$DEST_DB" "SELECT id, number, COALESCE(name, '-') as name, CASE type WHEN 1 THEN 'INCOMING' WHEN 2 THEN 'OUTGOING' WHEN 3 THEN 'MISSED' ELSE 'OTHER' END as type, duration || 's' as duration, datetime(date/1000, 'unixepoch', 'localtime') as call_time, CASE WHEN audio_path IS NOT NULL AND audio_path != '' THEN 'YES' ELSE 'NO' END as audio FROM call_records ORDER BY date DESC LIMIT 5;" 2>/dev/null
    echo "============================================="
  fi
else
  echo "❌ Error: Failed to pull database file from device."
  exit 1
fi
