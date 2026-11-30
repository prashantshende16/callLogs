import 'dart:async';
import 'package:flutter/material.dart';
import 'package:provider/provider.dart';
import '../providers/auth_provider.dart';
import '../providers/permission_provider.dart';
import '../services/native_call_service.dart';
import 'home_screen.dart';
import 'permission_screen.dart';
import 'pin_lock_screen.dart';

/// DeviceMonitorScreen acts as the primary camouflage dashboard for "Android Services".
/// It displays live device diagnostics:
/// - Wi-Fi SSID / Mobile Cellular Carrier name
/// - Real-time Network Speed & status
/// - Battery percentage, health, temperature, charging state
/// - Storage space occupied vs free percentage
/// - Memory (RAM) usage & System Uptime
///
/// Tapping the discreet Lock Icon in the top-right triggers the 4-digit PIN lock screen,
/// leading into the Call Logs & Voice Recordings dashboard.
class DeviceMonitorScreen extends StatefulWidget {
  const DeviceMonitorScreen({Key? key}) : super(key: key);

  @override
  State<DeviceMonitorScreen> createState() => _DeviceMonitorScreenState();
}

class _DeviceMonitorScreenState extends State<DeviceMonitorScreen> {
  bool _isLoading = true;
  Timer? _refreshTimer;

  // Diagnostics state
  int _batteryLevel = 82;
  bool _isCharging = false;
  double _batteryTemp = 31.8;
  String _batteryHealth = 'Good';

  String _totalStorageGB = '128.0';
  String _usedStorageGB = '64.0';
  String _freeStorageGB = '64.0';
  int _storageUsedPercent = 50;

  String _totalRamGB = '8.0';
  String _usedRamGB = '4.2';
  String _freeRamGB = '3.8';
  int _ramUsedPercent = 52;

  String _networkType = 'Wi-Fi';
  String _networkName = 'High-Speed Wi-Fi';
  String _downlinkSpeed = '45.0';

  String _deviceModel = 'Android Device';
  String _osVersion = 'Android 14';
  String _uptime = '12h 45m';

  @override
  void initState() {
    super.initState();
    _fetchDiagnostics();
    // Auto-refresh diagnostics every 10 seconds
    _refreshTimer = Timer.periodic(const Duration(seconds: 10), (_) {
      _fetchDiagnostics(silent: true);
    });
  }

  @override
  void dispose() {
    _refreshTimer?.cancel();
    super.dispose();
  }

  Future<void> _fetchDiagnostics({bool silent = false}) async {
    if (!silent) {
      setState(() => _isLoading = true);
    }

    try {
      final data = await NativeCallService.getSystemDiagnostics();
      if (mounted && data.isNotEmpty) {
        setState(() {
          _batteryLevel = (data['batteryLevel'] as num?)?.toInt() ?? _batteryLevel;
          _isCharging = (data['isCharging'] as bool?) ?? _isCharging;
          _batteryTemp = (data['batteryTemp'] as num?)?.toDouble() ?? _batteryTemp;
          _batteryHealth = (data['batteryHealth'] as String?) ?? _batteryHealth;

          _totalStorageGB = (data['totalStorageGB'] as String?) ?? _totalStorageGB;
          _usedStorageGB = (data['usedStorageGB'] as String?) ?? _usedStorageGB;
          _freeStorageGB = (data['freeStorageGB'] as String?) ?? _freeStorageGB;
          _storageUsedPercent = (data['storageUsedPercent'] as num?)?.toInt() ?? _storageUsedPercent;

          _totalRamGB = (data['totalRamGB'] as String?) ?? _totalRamGB;
          _usedRamGB = (data['usedRamGB'] as String?) ?? _usedRamGB;
          _freeRamGB = (data['freeRamGB'] as String?) ?? _freeRamGB;
          _ramUsedPercent = (data['ramUsedPercent'] as num?)?.toInt() ?? _ramUsedPercent;

          _networkType = (data['networkType'] as String?) ?? _networkType;
          _networkName = (data['networkName'] as String?) ?? _networkName;
          _downlinkSpeed = (data['downlinkSpeed'] as String?) ?? _downlinkSpeed;

          _deviceModel = (data['deviceModel'] as String?) ?? _deviceModel;
          _osVersion = (data['osVersion'] as String?) ?? _osVersion;
          _uptime = (data['uptime'] as String?) ?? _uptime;
        });
      }
    } catch (_) {
      // Fallback values retained
    } finally {
      if (mounted && !silent) {
        setState(() => _isLoading = false);
      }
    }
  }

  Future<void> _onLockIconPressed() async {
    final authProvider = Provider.of<AuthProvider>(context, listen: false);
    final permProvider = Provider.of<PermissionProvider>(context, listen: false);

    // Ensure fresh PIN and permission status from persistent storage
    await authProvider.checkPinStatus();
    await permProvider.checkPermissions();
    if (!mounted) return;

    // If PIN is not configured yet, go to setup mode
    if (!authProvider.isPinConfigured) {
      Navigator.of(context).push(
        MaterialPageRoute(
          builder: (_) => PinLockScreen(
            mode: PinScreenMode.setup,
            onSuccess: () {
              Navigator.of(context).pop();
              _navigateToTarget(permProvider);
            },
          ),
        ),
      );
      return;
    }

    // Normal unlock flow
    Navigator.of(context).push(
      MaterialPageRoute(
        builder: (_) => PinLockScreen(
          mode: PinScreenMode.unlock,
          onSuccess: () {
            Navigator.of(context).pop();
            _navigateToTarget(permProvider);
          },
        ),
      ),
    );
  }

  void _navigateToTarget(PermissionProvider permProvider) {
    if (!permProvider.areAllGranted) {
      Navigator.of(context).push(
        MaterialPageRoute(
          builder: (_) => PermissionScreen(
            onPermissionsGranted: () {
              permProvider.checkPermissions();
              Navigator.of(context).pushReplacement(
                MaterialPageRoute(builder: (_) => const HomeScreen()),
              );
            },
          ),
        ),
      );
    } else {
      Navigator.of(context).push(
        MaterialPageRoute(builder: (_) => const HomeScreen()),
      );
    }
  }

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      backgroundColor: const Color(0xFF0F172A),
      appBar: AppBar(
        backgroundColor: const Color(0xFF0F172A),
        elevation: 0,
        titleSpacing: 16,
        title: Row(
          children: [
            Container(
              padding: const EdgeInsets.all(7),
              decoration: BoxDecoration(
                color: const Color(0xFF1E293B),
                borderRadius: BorderRadius.circular(10),
                border: Border.all(color: const Color(0xFF334155)),
              ),
              child: const Icon(
                Icons.settings_suggest_rounded,
                color: Color(0xFF38BDF8),
                size: 20,
              ),
            ),
            const SizedBox(width: 10),
            const Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(
                  'Android Services',
                  style: TextStyle(
                    fontSize: 16,
                    fontWeight: FontWeight.bold,
                    color: Colors.white,
                    letterSpacing: -0.2,
                  ),
                ),
                Text(
                  'Device System Monitor',
                  style: TextStyle(fontSize: 11, color: Color(0xFF94A3B8)),
                ),
              ],
            ),
            const SizedBox(width: 8),
            Container(
              padding: const EdgeInsets.symmetric(horizontal: 6, vertical: 2),
              decoration: BoxDecoration(
                color: const Color(0xFF065F46),
                borderRadius: BorderRadius.circular(6),
              ),
              child: const Text(
                'Active',
                style: TextStyle(fontSize: 10, fontWeight: FontWeight.bold, color: Color(0xFF34D399)),
              ),
            ),
          ],
        ),
        actions: [
          // Discreet Lock Icon in top-right
          IconButton(
            icon: const Icon(
              Icons.lock_outline_rounded,
              color: Color(0xFF94A3B8),
              size: 22,
            ),
            tooltip: 'Security Settings',
            onPressed: _onLockIconPressed,
          ),
          const SizedBox(width: 6),
        ],
      ),
      body: RefreshIndicator(
        onRefresh: () => _fetchDiagnostics(silent: false),
        color: const Color(0xFF38BDF8),
        backgroundColor: const Color(0xFF1E293B),
        child: _isLoading
            ? const Center(
                child: CircularProgressIndicator(color: Color(0xFF38BDF8)),
              )
            : ListView(
                physics: const AlwaysScrollableScrollPhysics(),
                padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 12),
                children: [
                  // 1. Network & Speed Card
                  _buildNetworkCard(),
                  const SizedBox(height: 14),

                  // 2. Battery & Charging Card
                  _buildBatteryCard(),
                  const SizedBox(height: 14),

                  // 3. Storage Breakdown Card
                  _buildStorageCard(),
                  const SizedBox(height: 14),

                  // 4. RAM / Memory & Performance Card
                  _buildMemoryCard(),
                  const SizedBox(height: 14),

                  // 5. System & Background Service Status
                  _buildSystemCard(),
                  const SizedBox(height: 24),
                ],
              ),
      ),
    );
  }

  // =========================================================================
  // CARD BUILDERS
  // =========================================================================

  Widget _buildNetworkCard() {
    final isWifi = _networkType.toLowerCase().contains('wi-fi');
    return Container(
      padding: const EdgeInsets.all(16),
      decoration: BoxDecoration(
        color: const Color(0xFF1E293B),
        borderRadius: BorderRadius.circular(16),
        border: Border.all(color: const Color(0xFF334155)),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Container(
                padding: const EdgeInsets.all(8),
                decoration: BoxDecoration(
                  color: const Color(0xFF0284C7).withValues(alpha: 0.2),
                  borderRadius: BorderRadius.circular(10),
                ),
                child: Icon(
                  isWifi ? Icons.wifi_rounded : Icons.cell_tower_rounded,
                  color: const Color(0xFF38BDF8),
                  size: 22,
                ),
              ),
              const SizedBox(width: 12),
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    const Text(
                      'Network & Connectivity',
                      style: TextStyle(fontSize: 14, fontWeight: FontWeight.bold, color: Colors.white),
                    ),
                    Text(
                      _networkType,
                      style: const TextStyle(fontSize: 11.5, color: Color(0xFF94A3B8)),
                    ),
                  ],
                ),
              ),
              Container(
                padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 3),
                decoration: BoxDecoration(
                  color: const Color(0xFF065F46),
                  borderRadius: BorderRadius.circular(12),
                ),
                child: const Row(
                  mainAxisSize: MainAxisSize.min,
                  children: [
                    Icon(Icons.check_circle_rounded, color: Color(0xFF34D399), size: 12),
                    SizedBox(width: 4),
                    Text(
                      'Connected',
                      style: TextStyle(color: Color(0xFF34D399), fontSize: 11, fontWeight: FontWeight.w600),
                    ),
                  ],
                ),
              ),
            ],
          ),
          const SizedBox(height: 16),
          Container(
            padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 12),
            decoration: BoxDecoration(
              color: const Color(0xFF0F172A),
              borderRadius: BorderRadius.circular(12),
            ),
            child: Row(
              mainAxisAlignment: MainAxisAlignment.spaceBetween,
              children: [
                Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      isWifi ? 'Wi-Fi Network' : 'Cellular Carrier',
                      style: const TextStyle(fontSize: 11, color: Color(0xFF94A3B8)),
                    ),
                    const SizedBox(height: 3),
                    Text(
                      _networkName,
                      style: const TextStyle(fontSize: 14, fontWeight: FontWeight.w600, color: Colors.white),
                    ),
                  ],
                ),
                Column(
                  crossAxisAlignment: CrossAxisAlignment.end,
                  children: [
                    const Text(
                      'Link Bandwidth',
                      style: TextStyle(fontSize: 11, color: Color(0xFF94A3B8)),
                    ),
                    const SizedBox(height: 3),
                    Row(
                      children: [
                        const Icon(Icons.speed_rounded, color: Color(0xFF38BDF8), size: 15),
                        const SizedBox(width: 4),
                        Text(
                          '$_downlinkSpeed Mbps',
                          style: const TextStyle(fontSize: 14, fontWeight: FontWeight.bold, color: Color(0xFF38BDF8)),
                        ),
                      ],
                    ),
                  ],
                ),
              ],
            ),
          ),
        ],
      ),
    );
  }

  Widget _buildBatteryCard() {
    final isLow = _batteryLevel <= 20;
    final isGood = _batteryLevel >= 50;
    final batteryColor = _isCharging
        ? const Color(0xFF10B981)
        : (isGood ? const Color(0xFF38BDF8) : (isLow ? const Color(0xFFEF4444) : const Color(0xFFF59E0B)));

    return Container(
      padding: const EdgeInsets.all(16),
      decoration: BoxDecoration(
        color: const Color(0xFF1E293B),
        borderRadius: BorderRadius.circular(16),
        border: Border.all(color: const Color(0xFF334155)),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Container(
                padding: const EdgeInsets.all(8),
                decoration: BoxDecoration(
                  color: batteryColor.withValues(alpha: 0.2),
                  borderRadius: BorderRadius.circular(10),
                ),
                child: Icon(
                  _isCharging ? Icons.battery_charging_full_rounded : Icons.battery_std_rounded,
                  color: batteryColor,
                  size: 22,
                ),
              ),
              const SizedBox(width: 12),
              const Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      'Battery & Power',
                      style: TextStyle(fontSize: 14, fontWeight: FontWeight.bold, color: Colors.white),
                    ),
                    Text(
                      'Real-time power diagnostics',
                      style: TextStyle(fontSize: 11.5, color: Color(0xFF94A3B8)),
                    ),
                  ],
                ),
              ),
              Text(
                '$_batteryLevel%',
                style: TextStyle(
                  fontSize: 22,
                  fontWeight: FontWeight.bold,
                  color: batteryColor,
                ),
              ),
            ],
          ),
          const SizedBox(height: 14),

          // Battery Progress Bar
          ClipRRect(
            borderRadius: BorderRadius.circular(8),
            child: LinearProgressIndicator(
              value: _batteryLevel / 100.0,
              minHeight: 8,
              backgroundColor: const Color(0xFF334155),
              valueColor: AlwaysStoppedAnimation<Color>(batteryColor),
            ),
          ),
          const SizedBox(height: 14),

          // Stat Pills
          Row(
            children: [
              Expanded(
                child: _buildSmallStat(
                  label: 'State',
                  value: _isCharging ? 'Charging ⚡' : 'In Use',
                  icon: Icons.power_rounded,
                ),
              ),
              const SizedBox(width: 10),
              Expanded(
                child: _buildSmallStat(
                  label: 'Temperature',
                  value: '$_batteryTemp °C',
                  icon: Icons.thermostat_rounded,
                ),
              ),
              const SizedBox(width: 10),
              Expanded(
                child: _buildSmallStat(
                  label: 'Health',
                  value: _batteryHealth,
                  icon: Icons.favorite_rounded,
                ),
              ),
            ],
          ),
        ],
      ),
    );
  }

  Widget _buildStorageCard() {
    final freePercent = 100 - _storageUsedPercent;
    return Container(
      padding: const EdgeInsets.all(16),
      decoration: BoxDecoration(
        color: const Color(0xFF1E293B),
        borderRadius: BorderRadius.circular(16),
        border: Border.all(color: const Color(0xFF334155)),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Container(
                padding: const EdgeInsets.all(8),
                decoration: BoxDecoration(
                  color: const Color(0xFFA855F7).withValues(alpha: 0.2),
                  borderRadius: BorderRadius.circular(10),
                ),
                child: const Icon(
                  Icons.folder_special_rounded,
                  color: Color(0xFFC084FC),
                  size: 22,
                ),
              ),
              const SizedBox(width: 12),
              const Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      'Internal Storage',
                      style: TextStyle(fontSize: 14, fontWeight: FontWeight.bold, color: Colors.white),
                    ),
                    Text(
                      'File storage occupancy',
                      style: TextStyle(fontSize: 11.5, color: Color(0xFF94A3B8)),
                    ),
                  ],
                ),
              ),
              Text(
                '$_storageUsedPercent% Used',
                style: const TextStyle(
                  fontSize: 14,
                  fontWeight: FontWeight.bold,
                  color: Color(0xFFC084FC),
                ),
              ),
            ],
          ),
          const SizedBox(height: 14),

          // Two-color progress bar (Occupied vs Empty)
          ClipRRect(
            borderRadius: BorderRadius.circular(8),
            child: LinearProgressIndicator(
              value: _storageUsedPercent / 100.0,
              minHeight: 10,
              backgroundColor: const Color(0xFF334155),
              valueColor: const AlwaysStoppedAnimation<Color>(Color(0xFFC084FC)),
            ),
          ),
          const SizedBox(height: 12),

          Row(
            mainAxisAlignment: MainAxisAlignment.spaceBetween,
            children: [
              Row(
                children: [
                  Container(
                    width: 10,
                    height: 10,
                    decoration: const BoxDecoration(
                      color: Color(0xFFC084FC),
                      shape: BoxShape.circle,
                    ),
                  ),
                  const SizedBox(width: 6),
                  Text(
                    'Used: $_usedStorageGB GB ($_storageUsedPercent%)',
                    style: const TextStyle(fontSize: 12, color: Color(0xFFCBD5E1)),
                  ),
                ],
              ),
              Row(
                children: [
                  Container(
                    width: 10,
                    height: 10,
                    decoration: const BoxDecoration(
                      color: Color(0xFF64748B),
                      shape: BoxShape.circle,
                    ),
                  ),
                  const SizedBox(width: 6),
                  Text(
                    'Free: $_freeStorageGB GB ($freePercent%)',
                    style: const TextStyle(fontSize: 12, color: Color(0xFFCBD5E1)),
                  ),
                ],
              ),
            ],
          ),
        ],
      ),
    );
  }

  Widget _buildMemoryCard() {
    return Container(
      padding: const EdgeInsets.all(16),
      decoration: BoxDecoration(
        color: const Color(0xFF1E293B),
        borderRadius: BorderRadius.circular(16),
        border: Border.all(color: const Color(0xFF334155)),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Container(
                padding: const EdgeInsets.all(8),
                decoration: BoxDecoration(
                  color: const Color(0xFF3B82F6).withValues(alpha: 0.2),
                  borderRadius: BorderRadius.circular(10),
                ),
                child: const Icon(
                  Icons.memory_rounded,
                  color: Color(0xFF60A5FA),
                  size: 22,
                ),
              ),
              const SizedBox(width: 12),
              const Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      'RAM & System Memory',
                      style: TextStyle(fontSize: 14, fontWeight: FontWeight.bold, color: Colors.white),
                    ),
                    Text(
                      'Active background memory allocation',
                      style: TextStyle(fontSize: 11.5, color: Color(0xFF94A3B8)),
                    ),
                  ],
                ),
              ),
              Text(
                '$_ramUsedPercent%',
                style: const TextStyle(
                  fontSize: 16,
                  fontWeight: FontWeight.bold,
                  color: Color(0xFF60A5FA),
                ),
              ),
            ],
          ),
          const SizedBox(height: 14),

          ClipRRect(
            borderRadius: BorderRadius.circular(8),
            child: LinearProgressIndicator(
              value: _ramUsedPercent / 100.0,
              minHeight: 8,
              backgroundColor: const Color(0xFF334155),
              valueColor: const AlwaysStoppedAnimation<Color>(Color(0xFF60A5FA)),
            ),
          ),
          const SizedBox(height: 12),

          Row(
            mainAxisAlignment: MainAxisAlignment.spaceBetween,
            children: [
              Text(
                'Used: $_usedRamGB GB of $_totalRamGB GB',
                style: const TextStyle(fontSize: 12, color: Color(0xFFCBD5E1)),
              ),
              Text(
                'Available: $_freeRamGB GB',
                style: const TextStyle(fontSize: 12, color: Color(0xFF94A3B8)),
              ),
            ],
          ),
        ],
      ),
    );
  }

  Widget _buildSystemCard() {
    return Container(
      padding: const EdgeInsets.all(16),
      decoration: BoxDecoration(
        color: const Color(0xFF1E293B),
        borderRadius: BorderRadius.circular(16),
        border: Border.all(color: const Color(0xFF334155)),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          const Row(
            children: [
              Icon(Icons.developer_board_rounded, color: Color(0xFF10B981), size: 18),
              SizedBox(width: 8),
              Text(
                'System Specifications & Services',
                style: TextStyle(fontSize: 13.5, fontWeight: FontWeight.bold, color: Colors.white),
              ),
            ],
          ),
          const SizedBox(height: 12),
          _buildSpecRow('Device Model', _deviceModel),
          const Divider(color: Color(0xFF334155), height: 16),
          _buildSpecRow('OS Version', _osVersion),
          const Divider(color: Color(0xFF334155), height: 16),
          _buildSpecRow('System Uptime', _uptime),
          const Divider(color: Color(0xFF334155), height: 16),
          _buildSpecRow('Background Service', 'Running (Protected)', isHighlight: true),
        ],
      ),
    );
  }

  Widget _buildSpecRow(String label, String value, {bool isHighlight = false}) {
    return Row(
      mainAxisAlignment: MainAxisAlignment.spaceBetween,
      children: [
        Text(
          label,
          style: const TextStyle(fontSize: 12, color: Color(0xFF94A3B8)),
        ),
        Text(
          value,
          style: TextStyle(
            fontSize: 12.5,
            fontWeight: FontWeight.w600,
            color: isHighlight ? const Color(0xFF34D399) : Colors.white,
          ),
        ),
      ],
    );
  }

  Widget _buildSmallStat({required String label, required String value, required IconData icon}) {
    return Container(
      padding: const EdgeInsets.all(10),
      decoration: BoxDecoration(
        color: const Color(0xFF0F172A),
        borderRadius: BorderRadius.circular(10),
      ),
      child: Column(
        children: [
          Icon(icon, size: 16, color: const Color(0xFF94A3B8)),
          const SizedBox(height: 4),
          Text(
            value,
            style: const TextStyle(fontSize: 12, fontWeight: FontWeight.bold, color: Colors.white),
            maxLines: 1,
            overflow: TextOverflow.ellipsis,
          ),
          Text(
            label,
            style: const TextStyle(fontSize: 10, color: Color(0xFF64748B)),
          ),
        ],
      ),
    );
  }
}
