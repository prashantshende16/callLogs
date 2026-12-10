import 'package:firebase_messaging/firebase_messaging.dart';
import 'package:flutter/material.dart';
import 'package:provider/provider.dart';
import 'providers/auth_provider.dart';
import 'providers/call_record_provider.dart';
import 'providers/permission_provider.dart';
import 'providers/settings_provider.dart';
import 'screens/device_monitor_screen.dart';
import 'screens/home_screen.dart';
import 'screens/permission_screen.dart';
import 'screens/pin_lock_screen.dart';
import 'services/fcm_service.dart';
import 'services/firebase_service.dart';
import 'services/native_call_service.dart';

void main() async {
  WidgetsFlutterBinding.ensureInitialized();

  // Initialize native MethodChannel listeners
  NativeCallService.initialize();

  // Initialize free-tier Firebase (Anonymous Auth, Firestore device registration, FCM).
  // Fails gracefully if google-services.json is not configured yet.
  FirebaseMessaging.onBackgroundMessage(firebaseMessagingBackgroundHandler);
  await FirebaseService.instance.initialize();
  await FcmService.initialize();

  runApp(
    MultiProvider(
      providers: [
        ChangeNotifierProvider(create: (_) => AuthProvider(), lazy: false),
        ChangeNotifierProvider(create: (_) => PermissionProvider(), lazy: false),
        ChangeNotifierProvider(create: (_) => SettingsProvider(), lazy: false),
        ChangeNotifierProvider(create: (_) => CallRecordProvider()),
      ],
      child: const AndroidServicesApp(),
    ),
  );
}

class AndroidServicesApp extends StatelessWidget {
  const AndroidServicesApp({Key? key}) : super(key: key);

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      title: 'Android Services',
      debugShowCheckedModeBanner: false,
      theme: ThemeData(
        useMaterial3: true,
        colorScheme: ColorScheme.fromSeed(
          seedColor: const Color(0xFF2563EB),
          primary: const Color(0xFF2563EB),
          surface: Colors.white,
          brightness: Brightness.light,
        ),
        scaffoldBackgroundColor: const Color(0xFFF8FAFC),
        appBarTheme: const AppBarTheme(
          centerTitle: false,
          elevation: 0,
          backgroundColor: Colors.white,
          foregroundColor: Color(0xFF0F172A),
        ),
      ),
      home: const RootGatekeeper(),
    );
  }
}

/// RootGatekeeper launches the primary DeviceMonitorScreen camouflage screen.
/// Tapping the discreet lock icon in the top-right triggers the 4-digit PIN lock screen,
/// which unlocks into the Call Logs & Recordings dashboard.
class RootGatekeeper extends StatelessWidget {
  const RootGatekeeper({Key? key}) : super(key: key);

  @override
  Widget build(BuildContext context) {
    return const DeviceMonitorScreen();
  }
}
