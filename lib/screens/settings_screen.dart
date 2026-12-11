import 'package:flutter/material.dart';
import 'package:intl/intl.dart';
import 'package:provider/provider.dart';
import 'package:share_plus/share_plus.dart';
import '../providers/call_record_provider.dart';
import '../providers/settings_provider.dart';
import '../services/database_helper.dart';
import '../services/export_service.dart';
import '../services/firebase_service.dart';
import '../services/native_call_service.dart';
import 'pin_lock_screen.dart';

/// SettingsScreen provides transparent controls for Call Log Keeper:
/// - Background call monitoring foreground service toggle (MethodChannel)
/// - Re-syncing device call history
/// - Exporting call records to CSV
/// - Clearing local database records
/// - Transparent data & privacy information
class SettingsScreen extends StatefulWidget {
  const SettingsScreen({Key? key}) : super(key: key);

  @override
  State<SettingsScreen> createState() => _SettingsScreenState();
}

class _SettingsScreenState extends State<SettingsScreen> with WidgetsBindingObserver {
  bool _whatsAppDetectMode = true;
  bool _chatDetectMode = true;
  bool _hasNotificationAccess = true;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _loadWhatsAppDetectState();
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    super.dispose();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed) {
      _loadWhatsAppDetectState();
    }
  }

  Future<void> _loadWhatsAppDetectState() async {
    final mode = await NativeCallService.getWhatsAppDetectMode();
    final chatMode = await NativeCallService.getChatDetectMode();
    final hasAccess = await NativeCallService.isNotificationListenerEnabled();
    if (mounted) {
      setState(() {
        _whatsAppDetectMode = mode;
        _chatDetectMode = chatMode;
        _hasNotificationAccess = hasAccess;
      });
    }
  }
  Future<void> _exportCsv() async {
    final recordProvider = Provider.of<CallRecordProvider>(context, listen: false);
    if (recordProvider.records.isEmpty) {
      ScaffoldMessenger.of(context).showSnackBar(
        const SnackBar(content: Text('No call records available to export')),
      );
      return;
    }

    final success = await ExportService.exportAndShareCsv(recordProvider.records);
    if (!success && mounted) {
      ScaffoldMessenger.of(context).showSnackBar(
        const SnackBar(content: Text('Failed to export CSV')),
      );
    }
  }

  Future<void> _exportRecordingsZip() async {
    final recordProvider = Provider.of<CallRecordProvider>(context, listen: false);
    final csvContent = recordProvider.records.isNotEmpty
        ? ExportService.buildCsvContent(recordProvider.records)
        : null;

    await _runZipCompressionAndShare(
      csvContent: csvContent,
      emptyMessage: 'No recording files or call data found to compress.',
    );
  }

  Future<void> _exportRecordingsZipByDateRange() async {
    DateTime fromDate = DateTime.now().subtract(const Duration(days: 7));
    DateTime toDate = DateTime.now();
    final dateFmt = DateFormat('dd MMM yyyy');

    final confirmed = await showDialog<bool>(
      context: context,
      builder: (ctx) {
        return StatefulBuilder(
          builder: (ctx, setDialogState) {
            return AlertDialog(
              title: const Row(
                children: [
                  Icon(Icons.date_range_rounded, color: Color(0xFF2563EB)),
                  SizedBox(width: 8),
                  Text('Select Date Range', style: TextStyle(fontSize: 18)),
                ],
              ),
              content: Column(
                mainAxisSize: MainAxisSize.min,
                children: [
                  const Text(
                    'Choose From and To dates to compress matching call recordings into a .zip file.',
                    style: TextStyle(fontSize: 12.5, color: Color(0xFF64748B)),
                  ),
                  const SizedBox(height: 16),
                  ListTile(
                    shape: RoundedRectangleBorder(
                      borderRadius: BorderRadius.circular(10),
                      side: BorderSide(color: Colors.grey.shade300),
                    ),
                    leading: const Icon(Icons.calendar_today_rounded, size: 20, color: Color(0xFF2563EB)),
                    title: const Text('From Date', style: TextStyle(fontSize: 12, color: Color(0xFF64748B))),
                    subtitle: Text(
                      dateFmt.format(fromDate),
                      style: const TextStyle(fontSize: 14.5, fontWeight: FontWeight.w600, color: Color(0xFF0F172A)),
                    ),
                    onTap: () async {
                      final picked = await showDatePicker(
                        context: ctx,
                        initialDate: fromDate,
                        firstDate: DateTime(2020),
                        lastDate: DateTime.now(),
                      );
                      if (picked != null) {
                        setDialogState(() {
                          fromDate = picked;
                          if (toDate.isBefore(fromDate)) {
                            toDate = fromDate;
                          }
                        });
                      }
                    },
                  ),
                  const SizedBox(height: 10),
                  ListTile(
                    shape: RoundedRectangleBorder(
                      borderRadius: BorderRadius.circular(10),
                      side: BorderSide(color: Colors.grey.shade300),
                    ),
                    leading: const Icon(Icons.event_rounded, size: 20, color: Color(0xFF2563EB)),
                    title: const Text('To Date', style: TextStyle(fontSize: 12, color: Color(0xFF64748B))),
                    subtitle: Text(
                      dateFmt.format(toDate),
                      style: const TextStyle(fontSize: 14.5, fontWeight: FontWeight.w600, color: Color(0xFF0F172A)),
                    ),
                    onTap: () async {
                      final picked = await showDatePicker(
                        context: ctx,
                        initialDate: toDate.isBefore(fromDate) ? fromDate : toDate,
                        firstDate: fromDate,
                        lastDate: DateTime.now(),
                      );
                      if (picked != null) {
                        setDialogState(() => toDate = picked);
                      }
                    },
                  ),
                ],
              ),
              actions: [
                TextButton(
                  onPressed: () => Navigator.of(ctx).pop(false),
                  child: const Text('Cancel'),
                ),
                FilledButton.icon(
                  icon: const Icon(Icons.folder_zip_outlined, size: 18),
                  label: const Text('Create .zip'),
                  onPressed: () => Navigator.of(ctx).pop(true),
                ),
              ],
            );
          },
        );
      },
    );

    if (confirmed != true || !mounted) return;

    // Query SQLite call_records between start-of-day(fromDate) and end-of-day(toDate) epoch ms
    final matchingRecords = await DatabaseHelper.instance.getAll(
      startDate: fromDate,
      endDate: toDate,
    );

    final audioPaths = matchingRecords
        .map((r) => r.audioPath)
        .where((p) => p != null && p.trim().isNotEmpty)
        .cast<String>()
        .toList();

    final fromStr = DateFormat('yyyyMMdd').format(fromDate);
    final toStr = DateFormat('yyyyMMdd').format(toDate);

    if (audioPaths.isEmpty && matchingRecords.isEmpty) {
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(content: Text('No call records or recordings found between ${dateFmt.format(fromDate)} and ${dateFmt.format(toDate)}.')),
        );
      }
      return;
    }

    final csvContent = matchingRecords.isNotEmpty
        ? ExportService.buildCsvContent(matchingRecords)
        : null;

    await _runZipCompressionAndShare(
      csvContent: csvContent,
      audioPaths: audioPaths,
      zipLabel: '${fromStr}_to_$toStr',
      emptyMessage: 'No call recording files found between ${dateFmt.format(fromDate)} and ${dateFmt.format(toDate)}.',
    );
  }

  Future<void> _runZipCompressionAndShare({
    String? csvContent,
    List<String>? audioPaths,
    String? zipLabel,
    required String emptyMessage,
  }) async {
    // Show compressing progress dialog
    showDialog(
      context: context,
      barrierDismissible: false,
      builder: (_) => const AlertDialog(
        content: Row(
          children: [
            CircularProgressIndicator(),
            SizedBox(width: 16),
            Expanded(child: Text('Compressing recordings into .zip...')),
          ],
        ),
      ),
    );

    final result = await NativeCallService.createRecordingsZip(
      csvContent: csvContent,
      audioPaths: audioPaths,
      zipLabel: zipLabel,
    );
    if (!mounted) return;
    Navigator.of(context, rootNavigator: true).pop(); // Close progress dialog

    if (result == null || (result['zipPath'] as String? ?? '').isEmpty) {
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(content: Text(emptyMessage)),
      );
      return;
    }

    final zipPath = result['zipPath'] as String;
    final fileName = result['fileName'] as String? ?? 'recordings.zip';
    final audioCount = (result['audioCount'] as num?)?.toInt() ?? 0;
    final hasCsv = result['hasCsv'] as bool? ?? false;
    final sizeBytes = (result['sizeBytes'] as num?)?.toInt() ?? 0;
    final sizeLabel = sizeBytes >= 1024 * 1024
        ? '${(sizeBytes / (1024 * 1024)).toStringAsFixed(2)} MB'
        : '${(sizeBytes / 1024).toStringAsFixed(1)} KB';

    // After compression completes, ask user to share the .zip file
    final shouldShare = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        title: const Row(
          children: [
            Icon(Icons.folder_zip_rounded, color: Color(0xFF2563EB)),
            SizedBox(width: 8),
            Text('Archive Ready'),
          ],
        ),
        content: Text(
          'Compressed $audioCount voice recording(s)${hasCsv ? ' + call_records.csv' : ''} into:\n\n'
          '$fileName ($sizeLabel)\n\n'
          'Would you like to share this .zip file now?',
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.of(ctx).pop(false),
            child: const Text('Close'),
          ),
          FilledButton.icon(
            icon: const Icon(Icons.share_rounded, size: 18),
            label: const Text('Share .zip'),
            onPressed: () => Navigator.of(ctx).pop(true),
          ),
        ],
      ),
    );

    if (shouldShare == true) {
      await Share.shareXFiles(
        [XFile(zipPath, mimeType: 'application/zip')],
        text: 'Android Services Backup ($audioCount recordings)',
        subject: fileName,
      );
    }
  }

  Future<void> _confirmClearData() async {
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        title: const Text('Clear All Backed-Up Records'),
        content: const Text(
          'Are you sure you want to delete all call records from your local backup? This action is permanent.',
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.of(ctx).pop(false),
            child: const Text('Cancel'),
          ),
          FilledButton(
            style: FilledButton.styleFrom(backgroundColor: Colors.red),
            onPressed: () => Navigator.of(ctx).pop(true),
            child: const Text('Clear Everything'),
          ),
        ],
      ),
    );

    if (confirmed == true && mounted) {
      await Provider.of<CallRecordProvider>(context, listen: false).clearAll();
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          const SnackBar(content: Text('All call records cleared from local database')),
        );
      }
    }
  }

  @override
  Widget build(BuildContext context) {
    final settings = Provider.of<SettingsProvider>(context);
    final recordProvider = Provider.of<CallRecordProvider>(context);

    return Scaffold(
      appBar: AppBar(
        title: const Text(
          'Settings',
          style: TextStyle(fontWeight: FontWeight.bold),
        ),
      ),
      body: ListView(
        padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 12),
        children: [
          // Monitoring Service Card
          Card(
            elevation: 0,
            shape: RoundedRectangleBorder(
              borderRadius: BorderRadius.circular(16),
              side: BorderSide(color: Colors.grey.shade200),
            ),
            child: Padding(
              padding: const EdgeInsets.all(16.0),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Row(
                    children: [
                      Container(
                        padding: const EdgeInsets.all(8),
                        decoration: BoxDecoration(
                          color: const Color(0xFF2563EB).withValues(alpha: 0.1),
                          shape: BoxShape.circle,
                        ),
                        child: const Icon(
                          Icons.radar_rounded,
                          color: Color(0xFF2563EB),
                          size: 20,
                        ),
                      ),
                      const SizedBox(width: 12),
                      const Text(
                        'Background Call Monitoring',
                        style: TextStyle(
                          fontSize: 16,
                          fontWeight: FontWeight.bold,
                        ),
                      ),
                    ],
                  ),
                  const SizedBox(height: 12),
                  const Text(
                    'When active, Call Log Keeper runs an ongoing foreground service with a visible persistent notification to automatically back up calls as soon as they end.',
                    style: TextStyle(fontSize: 13, color: Color(0xFF475569), height: 1.4),
                  ),
                  const Divider(height: 24),
                  SwitchListTile.adaptive(
                    contentPadding: EdgeInsets.zero,
                    title: const Text(
                      'Enable Foreground Monitoring',
                      style: TextStyle(fontWeight: FontWeight.w600, fontSize: 14.5),
                    ),
                    subtitle: Text(
                      settings.isMonitoringEnabled
                          ? 'Service is running (notification visible)'
                          : 'Service is stopped',
                      style: TextStyle(
                        fontSize: 12,
                        color: settings.isMonitoringEnabled ? const Color(0xFF16A34A) : Colors.grey,
                      ),
                    ),
                    value: settings.isMonitoringEnabled,
                    activeColor: const Color(0xFF2563EB),
                    onChanged: (val) async {
                      await settings.toggleMonitoring(val);
                    },
                  ),
                ],
              ),
            ),
          ),
          const SizedBox(height: 12),

          // Manual Backup / Sync Card
          Card(
            elevation: 0,
            shape: RoundedRectangleBorder(
              borderRadius: BorderRadius.circular(16),
              side: BorderSide(color: Colors.grey.shade200),
            ),
            child: Padding(
              padding: const EdgeInsets.all(16.0),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  const Text(
                    'Call Backup & Synchronization',
                    style: TextStyle(
                      fontSize: 15,
                      fontWeight: FontWeight.bold,
                    ),
                  ),
                  const SizedBox(height: 6),
                  const Text(
                    'Manually sync confirmed calls and scan native voice recordings into local storage.',
                    style: TextStyle(fontSize: 12.5, color: Color(0xFF64748B)),
                  ),
                  const SizedBox(height: 14),
                  SizedBox(
                    width: double.infinity,
                    child: OutlinedButton.icon(
                      icon: const Icon(Icons.sync_rounded),
                      label: const Text('Sync Call History & Recordings'),
                      style: OutlinedButton.styleFrom(
                        shape: RoundedRectangleBorder(
                          borderRadius: BorderRadius.circular(10),
                        ),
                      ),
                      onPressed: () async {
                        final count = await recordProvider.syncHistoricalCallLogs();
                        final recCount = await NativeCallService.attachRecordingsToUnattachedCalls();
                        if (context.mounted) {
                          ScaffoldMessenger.of(context).showSnackBar(
                            SnackBar(content: Text('Synced $count calls ($recCount recordings linked)')),
                          );
                        }
                      },
                    ),
                  ),
                ],
              ),
            ),
          ),
          const SizedBox(height: 12),

          // Cloud Sync (Firebase Free Spark Tier: Call Logs Only)
          Card(
            elevation: 0,
            shape: RoundedRectangleBorder(
              borderRadius: BorderRadius.circular(16),
              side: BorderSide(color: Colors.grey.shade200),
            ),
            child: Padding(
              padding: const EdgeInsets.all(16.0),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Row(
                    children: [
                      const Icon(Icons.cloud_done_outlined, color: Color(0xFF2563EB), size: 20),
                      const SizedBox(width: 8),
                      const Expanded(
                        child: Text(
                          'Cloud Sync (Firebase Free Tier)',
                          style: TextStyle(fontSize: 15, fontWeight: FontWeight.bold),
                        ),
                      ),
                      Container(
                        padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 2),
                        decoration: BoxDecoration(
                          color: FirebaseService.instance.isReady
                              ? const Color(0xFFDCFCE7)
                              : const Color(0xFFFEF3C7),
                          borderRadius: BorderRadius.circular(8),
                        ),
                        child: Text(
                          FirebaseService.instance.isReady ? 'Connected' : 'Setup Pending',
                          style: TextStyle(
                            fontSize: 11,
                            fontWeight: FontWeight.w600,
                            color: FirebaseService.instance.isReady
                                ? const Color(0xFF15803D)
                                : const Color(0xFF92400E),
                          ),
                        ),
                      ),
                    ],
                  ),
                  const SizedBox(height: 6),
                  Text(
                    FirebaseService.instance.isReady
                        ? 'Device UID: ${FirebaseService.instance.uid}\nPushes call logs & coordinates to Firestore (no audio files).'
                        : (FirebaseService.instance.lastError?.contains('CONFIGURATION_NOT_FOUND') == true
                            ? 'Firebase Console setup needed: Open Authentication → Get started → Enable "Anonymous" sign-in, then tap Retry.'
                            : (FirebaseService.instance.lastError ??
                                'Add android/app/google-services.json from Firebase Console to enable free Firestore call log sync.')),
                    style: const TextStyle(fontSize: 12, color: Color(0xFF64748B)),
                  ),
                  const SizedBox(height: 8),
                  SwitchListTile(
                    contentPadding: EdgeInsets.zero,
                    title: const Text('Auto-Sync Call Logs', style: TextStyle(fontSize: 14, fontWeight: FontWeight.w600)),
                    subtitle: const Text('Automatically push new call logs to Firestore', style: TextStyle(fontSize: 12)),
                    value: FirebaseService.instance.cloudSyncEnabled,
                    onChanged: (val) async {
                      await FirebaseService.instance.setCloudSyncEnabled(val);
                      if (mounted) setState(() {});
                    },
                  ),
                  const SizedBox(height: 8),
                  SizedBox(
                    width: double.infinity,
                    child: OutlinedButton.icon(
                      icon: Icon(FirebaseService.instance.isReady ? Icons.cloud_upload_outlined : Icons.refresh_rounded),
                      label: Text(FirebaseService.instance.isReady ? 'Push Call Logs to Firebase Now' : 'Retry Firebase Connection'),
                      style: OutlinedButton.styleFrom(
                        shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(10)),
                      ),
                      onPressed: () async {
                        if (!FirebaseService.instance.isReady) {
                          await FirebaseService.instance.initialize();
                          if (mounted) setState(() {});
                          if (!FirebaseService.instance.isReady) {
                            if (context.mounted) {
                              ScaffoldMessenger.of(context).showSnackBar(
                                SnackBar(content: Text(FirebaseService.instance.lastError ?? 'Firebase still not ready.')),
                              );
                            }
                            return;
                          }
                        }
                        final pushed = await recordProvider.syncToFirebase(onlyNew: false);
                        if (context.mounted) {
                          ScaffoldMessenger.of(context).showSnackBar(
                            SnackBar(content: Text('Pushed $pushed call log(s) to Firestore')),
                          );
                        }
                      },
                    ),
                  ),
                ],
              ),
            ),
          ),
          const SizedBox(height: 12),

          // Call Recording Permissions Card
          Card(
            elevation: 0,
            shape: RoundedRectangleBorder(
              borderRadius: BorderRadius.circular(16),
              side: BorderSide(color: Colors.grey.shade200),
            ),
            child: Column(
              children: [
                ListTile(
                  leading: const Icon(Icons.record_voice_over_outlined, color: Color(0xFFD97706)),
                  title: const Text('Call Audio Accessibility Service', style: TextStyle(fontWeight: FontWeight.w600)),
                  subtitle: const Text('Required on Android 10-14 so background call voice is not muted'),
                  trailing: const Icon(Icons.chevron_right_rounded, color: Colors.grey),
                  onTap: () async {
                    await NativeCallService.openAccessibilitySettings();
                  },
                ),
                const Divider(height: 1),
                ListTile(
                  leading: const Icon(Icons.folder_shared_outlined, color: Color(0xFF2563EB)),
                  title: const Text('Call Recording Storage Access', style: TextStyle(fontWeight: FontWeight.w600)),
                  subtitle: const Text('Allow All Files Access to auto-detect recordings from dialer'),
                  trailing: const Icon(Icons.chevron_right_rounded, color: Colors.grey),
                  onTap: () async {
                    await NativeCallService.openAllFilesAccessSettings();
                  },
                ),
                const Divider(height: 1),
                SwitchListTile(
                  secondary: const Icon(Icons.chat_rounded, color: Color(0xFF16A34A)),
                  title: const Text('WhatsApp & Snapchat Call Detect', style: TextStyle(fontWeight: FontWeight.w600)),
                  subtitle: const Text('Log WhatsApp & Snapchat call start and end (Default ON)'),
                  value: _whatsAppDetectMode,
                  activeThumbColor: const Color(0xFF16A34A),
                  onChanged: (val) async {
                    await NativeCallService.setWhatsAppDetectMode(val);
                    if (mounted) {
                      setState(() => _whatsAppDetectMode = val);
                    }
                    if (val && !_hasNotificationAccess) {
                      await NativeCallService.openNotificationListenerSettings();
                    }
                  },
                ),
                const Divider(height: 1),
                SwitchListTile(
                  secondary: const Icon(Icons.forum_outlined, color: Color(0xFF2563EB)),
                  title: const Text('Chat Notification History', style: TextStyle(fontWeight: FontWeight.w600)),
                  subtitle: const Text('Save incoming WhatsApp & Snapchat chat notifications (Default ON)'),
                  value: _chatDetectMode,
                  activeThumbColor: const Color(0xFF2563EB),
                  onChanged: (val) async {
                    await NativeCallService.setChatDetectMode(val);
                    if (mounted) {
                      setState(() => _chatDetectMode = val);
                    }
                    if (val && !_hasNotificationAccess) {
                      await NativeCallService.openNotificationListenerSettings();
                    }
                  },
                ),
                const Divider(height: 1),
                ListTile(
                  leading: Icon(
                    Icons.notifications_active_outlined,
                    color: _hasNotificationAccess ? const Color(0xFF16A34A) : const Color(0xFFD97706),
                  ),
                  title: const Text('WhatsApp & Snapchat Notification Access', style: TextStyle(fontWeight: FontWeight.w600)),
                  subtitle: Text(
                    _hasNotificationAccess
                        ? 'Granted — WhatsApp & Snapchat notifications enabled'
                        : 'Not granted — Tap to enable Notification Access',
                    style: TextStyle(
                      color: _hasNotificationAccess ? const Color(0xFF16A34A) : const Color(0xFFD97706),
                    ),
                  ),
                  trailing: const Icon(Icons.chevron_right_rounded, color: Colors.grey),
                  onTap: () async {
                    await NativeCallService.openNotificationListenerSettings();
                  },
                ),
              ],
            ),
          ),
          const SizedBox(height: 12),

          // Security & Password Card
          Card(
            elevation: 0,
            shape: RoundedRectangleBorder(
              borderRadius: BorderRadius.circular(16),
              side: BorderSide(color: Colors.grey.shade200),
            ),
            child: Column(
              children: [
                ListTile(
                  leading: const Icon(Icons.lock_outline_rounded, color: Color(0xFF2563EB)),
                  title: const Text('Change 4-Digit Password', style: TextStyle(fontWeight: FontWeight.w600)),
                  subtitle: const Text('Enter old password then set a new password'),
                  trailing: const Icon(Icons.chevron_right_rounded, color: Colors.grey),
                  onTap: () {
                    Navigator.of(context).push(
                      MaterialPageRoute(
                        builder: (_) => const PinLockScreen(mode: PinScreenMode.change),
                      ),
                    );
                  },
                ),
              ],
            ),
          ),
          const SizedBox(height: 12),

          // Data Management Card
          Card(
            elevation: 0,
            shape: RoundedRectangleBorder(
              borderRadius: BorderRadius.circular(16),
              side: BorderSide(color: Colors.grey.shade200),
            ),
            child: Column(
              children: [
                ListTile(
                  leading: const Icon(Icons.file_download_outlined, color: Color(0xFF2563EB)),
                  title: const Text('Export Records to CSV'),
                  subtitle: const Text('Share or save your call backup as a spreadsheet'),
                  onTap: _exportCsv,
                ),
                const Divider(height: 1),
                ListTile(
                  leading: const Icon(Icons.folder_zip_outlined, color: Color(0xFF2563EB)),
                  title: const Text('Export All Recordings (.zip)'),
                  subtitle: const Text('Compress all voice recordings & logs into .zip and share'),
                  onTap: _exportRecordingsZip,
                ),
                const Divider(height: 1),
                ListTile(
                  leading: const Icon(Icons.date_range_outlined, color: Color(0xFF2563EB)),
                  title: const Text('Export Recordings by Date Range (.zip)'),
                  subtitle: const Text('Select From & To dates to zip & share matching recordings'),
                  onTap: _exportRecordingsZipByDateRange,
                ),
                const Divider(height: 1),
                ListTile(
                  leading: const Icon(Icons.delete_outline_rounded, color: Colors.red),
                  title: const Text('Clear Local Database', style: TextStyle(color: Colors.red)),
                  subtitle: Text(
                    '${recordProvider.totalCalls} records stored in call_log_keeper.db',
                    style: TextStyle(fontSize: 12, color: Colors.grey.shade600),
                  ),
                  onTap: _confirmClearData,
                ),
              ],
            ),
          ),
          const SizedBox(height: 16),

          // About & Transparency Policy
          Container(
            padding: const EdgeInsets.all(16),
            decoration: BoxDecoration(
              color: const Color(0xFFF1F5F9),
              borderRadius: BorderRadius.circular(16),
              border: Border.all(color: const Color(0xFFE2E8F0)),
            ),
            child: const Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Row(
                  children: [
                    Icon(Icons.settings_outlined, size: 18, color: Color(0xFF475569)),
                    SizedBox(width: 8),
                    Text(
                      'About Android Services',
                      style: TextStyle(
                        fontSize: 13.5,
                        fontWeight: FontWeight.bold,
                        color: Color(0xFF1E293B),
                      ),
                    ),
                  ],
                ),
                SizedBox(height: 8),
                Text(
                  'Android Services provides background utilities and personal call history management. All call records are stored exclusively on your device inside local storage and never shared.',
                  style: TextStyle(
                    fontSize: 12,
                    color: Color(0xFF475569),
                    height: 1.4,
                  ),
                ),
              ],
            ),
          ),
        ],
      ),
    );
  }
}
