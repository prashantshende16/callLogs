import 'package:firebase_core/firebase_core.dart';
import 'package:firebase_messaging/firebase_messaging.dart';
import 'package:flutter/foundation.dart';
import 'database_helper.dart';
import 'firebase_service.dart';
import 'native_call_service.dart';

/// Top-level background message handler required by Firebase Messaging.
@pragma('vm:entry-point')
Future<void> firebaseMessagingBackgroundHandler(RemoteMessage message) async {
  try {
    if (Firebase.apps.isEmpty) {
      await Firebase.initializeApp();
    }
    if (kDebugMode) {
      print('FCM background message received: ${message.messageId}');
    }
  } catch (_) {}
}

/// FcmService handles foreground, background, and notification-open events.
class FcmService {
  static bool _initialized = false;

  static Future<void> initialize() async {
    if (_initialized || !FirebaseService.instance.isInitialized) return;
    _initialized = true;

    try {
      FirebaseMessaging.onMessage.listen((RemoteMessage message) async {
        if (kDebugMode) {
          print('FCM foreground message: ${message.notification?.title} - ${message.notification?.body}');
        }
        await _syncAllLogsOnNotification();
      });

      FirebaseMessaging.onMessageOpenedApp.listen((RemoteMessage message) async {
        if (kDebugMode) {
          print('FCM notification opened app: ${message.data}');
        }
        await NativeCallService.clearFcmNotifications();
        await _syncAllLogsOnNotification();
      });

      final initialMessage = await FirebaseMessaging.instance.getInitialMessage();
      if (initialMessage != null) {
        if (kDebugMode) {
          print('App launched from FCM notification: ${initialMessage.data}');
        }
        await NativeCallService.clearFcmNotifications();
        await _syncAllLogsOnNotification();
      }
    } catch (e) {
      if (kDebugMode) {
        print('FcmService init error: $e');
      }
    }
  }

  static Future<void> _syncAllLogsOnNotification() async {
    if (!FirebaseService.instance.isReady || !FirebaseService.instance.cloudSyncEnabled) {
      return;
    }
    try {
      final allRecords = await DatabaseHelper.instance.getAll();
      await FirebaseService.instance.syncCallLogsToFirestore(
        allRecords,
        onlyNewSinceLastSync: false,
      );
    } catch (e) {
      if (kDebugMode) {
        print('FCM-triggered Firestore sync error: $e');
      }
    }
  }
}
