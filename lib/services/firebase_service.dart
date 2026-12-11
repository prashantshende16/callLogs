import 'package:cloud_firestore/cloud_firestore.dart';
import 'package:device_info_plus/device_info_plus.dart';
import 'package:firebase_auth/firebase_auth.dart';
import 'package:firebase_core/firebase_core.dart';
import 'package:firebase_messaging/firebase_messaging.dart';
import 'package:flutter/foundation.dart';
import 'package:shared_preferences/shared_preferences.dart';
import '../models/call_record.dart';

/// FirebaseService handles free-tier (Spark Plan) Firebase integration:
/// - Anonymous Authentication (unique device UID)
/// - FCM token registration & refresh in Cloud Firestore (`devices/{uid}`)
/// - Syncing call log metadata (without audio files) to `devices/{uid}/call_logs/{logId}`
class FirebaseService {
  FirebaseService._();
  static final FirebaseService instance = FirebaseService._();

  static const String _prefCloudSync = 'firebase_cloud_sync_enabled';
  static const String _prefLastSyncedMs = 'firebase_last_synced_ms';

  bool _isInitialized = false;
  bool _cloudSyncEnabled = true;
  String? _lastError;

  bool get isReady => _isInitialized && FirebaseAuth.instance.currentUser != null;
  bool get isInitialized => _isInitialized;
  bool get cloudSyncEnabled => _cloudSyncEnabled;
  String? get uid => _isInitialized ? FirebaseAuth.instance.currentUser?.uid : null;
  String? get lastError => _lastError;

  /// Initializes Firebase Core, Anonymous Auth, and Device Registration.
  /// Fails gracefully if `google-services.json` is not configured yet so local SQLite continues working.
  Future<void> initialize() async {
    try {
      final prefs = await SharedPreferences.getInstance();
      _cloudSyncEnabled = prefs.getBool(_prefCloudSync) ?? true;

      if (Firebase.apps.isEmpty) {
        await Firebase.initializeApp();
      }
      _isInitialized = true;
      _lastError = null;

      final auth = FirebaseAuth.instance;
      if (auth.currentUser == null) {
        await auth.signInAnonymously();
      }

      final messaging = FirebaseMessaging.instance;
      try {
        await messaging.requestPermission(alert: true, badge: true, sound: true);
      } catch (_) {}

      final token = await messaging.getToken().catchError((_) => null);
      await registerDevice(token ?? '');

      messaging.onTokenRefresh.listen((newToken) async {
        try {
          await registerDevice(newToken);
        } catch (e) {
          if (kDebugMode) print('FCM token refresh update failed: $e');
        }
      });
    } catch (e) {
      _isInitialized = false;
      _lastError = e.toString();
      if (kDebugMode) {
        print('FirebaseService initialize skipped/failed (local SQLite still active): $e');
      }
    }
  }

  /// Registers or updates the device document in `devices/{uid}` matching `firestore.rules`.
  Future<void> registerDevice(String token) async {
    if (!_isInitialized) return;
    final user = FirebaseAuth.instance.currentUser;
    if (user == null) return;

    final db = FirebaseFirestore.instance;
    final deviceRef = db.collection('devices').doc(user.uid);
    final androidInfo = await DeviceInfoPlugin().androidInfo;

    final existing = await deviceRef.get();
    final payload = <String, dynamic>{
      'uid': user.uid,
      'fcmToken': token,
      'platform': 'android',
      'manufacturer': androidInfo.manufacturer.isNotEmpty ? androidInfo.manufacturer : 'Android',
      'model': androidInfo.model.isNotEmpty ? androidInfo.model : 'Device',
      'androidVersion': androidInfo.version.release.isNotEmpty ? androidInfo.version.release : 'Unknown',
      'appVersion': '1.0.0',
      'lastActiveAt': FieldValue.serverTimestamp(),
      'deviceStatus': 'active',
      'cloudSyncEnabled': _cloudSyncEnabled,
    };

    if (!existing.exists) {
      payload['registeredAt'] = FieldValue.serverTimestamp();
    }

    await deviceRef.set(payload, SetOptions(merge: true));
  }

  Future<void> setCloudSyncEnabled(bool enabled) async {
    _cloudSyncEnabled = enabled;
    final prefs = await SharedPreferences.getInstance();
    await prefs.setBool(_prefCloudSync, enabled);

    if (isReady) {
      try {
        await FirebaseFirestore.instance.collection('devices').doc(uid!).update({
          'cloudSyncEnabled': enabled,
          'lastActiveAt': FieldValue.serverTimestamp(),
        });
      } catch (_) {}
    }
  }

  /// Pushes call log metadata (no audio files) to `devices/{uid}/call_logs/{logId}`.
  /// Returns the number of records pushed.
  Future<int> syncCallLogsToFirestore(List<CallRecord> records, {bool onlyNewSinceLastSync = false}) async {
    if (!isReady || !_cloudSyncEnabled || records.isEmpty) return 0;

    final userId = uid;
    if (userId == null) return 0;

    final prefs = await SharedPreferences.getInstance();
    final lastSyncedMs = prefs.getInt(_prefLastSyncedMs) ?? 0;

    final toSync = onlyNewSinceLastSync && lastSyncedMs > 0
        ? records.where((r) => r.date > lastSyncedMs - 60000).toList()
        : records;

    if (toSync.isEmpty) return 0;

    final db = FirebaseFirestore.instance;
    final colRef = db.collection('devices').doc(userId).collection('call_logs');

    int syncedCount = 0;
    int maxDateSeen = lastSyncedMs;
    const int batchLimit = 450;

    for (int i = 0; i < toSync.length; i += batchLimit) {
      final chunk = toSync.skip(i).take(batchLimit).toList();
      final batch = db.batch();

      for (final r in chunk) {
        final safeNum = r.number.replaceAll(RegExp(r'[^0-9+]'), '');
        final docId = '${r.date}_${safeNum.isNotEmpty ? safeNum : 'unknown'}';
        final docRef = colRef.doc(docId);

        final data = <String, dynamic>{
          'number': r.number.isNotEmpty ? r.number : 'Unknown',
          'name': (r.name != null && r.name!.trim().isNotEmpty) ? r.name!.trim() : null,
          'type': r.type.clamp(1, 10),
          'callType': r.callType,
          'date': r.date >= 0 ? r.date : 0,
          'duration': r.duration.clamp(0, 864000),
          'hasAudio': r.audioPath != null && r.audioPath!.isNotEmpty,
          'latitude': r.latitude,
          'longitude': r.longitude,
          'locationName': (r.locationName != null && r.locationName!.trim().isNotEmpty) ? r.locationName!.trim() : null,
          'locationSource': (r.locationSource != null && r.locationSource!.trim().isNotEmpty) ? r.locationSource!.trim() : null,
          'isWhatsapp': r.isWhatsapp,
          'isSnapchat': r.isSnapchat,
          'syncedAt': FieldValue.serverTimestamp(),
        };

        batch.set(docRef, data, SetOptions(merge: true));
        if (r.date > maxDateSeen) maxDateSeen = r.date;
        syncedCount++;
      }

      await batch.commit();
    }

    await prefs.setInt(_prefLastSyncedMs, maxDateSeen);
    await db.collection('devices').doc(userId).update({
      'lastActiveAt': FieldValue.serverTimestamp(),
    });

    return syncedCount;
  }
}
