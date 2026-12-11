import 'package:flutter/material.dart';
import 'package:intl/intl.dart';
import '../services/database_helper.dart';

/// Displays incoming WhatsApp & Snapchat chat messages captured from notifications.
class ChatMessagesScreen extends StatefulWidget {
  const ChatMessagesScreen({Key? key}) : super(key: key);

  @override
  State<ChatMessagesScreen> createState() => _ChatMessagesScreenState();
}

class _ChatMessagesScreenState extends State<ChatMessagesScreen> {
  List<Map<String, dynamic>> _messages = [];
  bool _loading = true;
  String _selectedApp = 'All';
  String _searchQuery = '';

  @override
  void initState() {
    super.initState();
    _loadMessages();
  }

  Future<void> _loadMessages() async {
    setState(() => _loading = true);
    final rows = await DatabaseHelper.instance.getChatMessages(
      appFilter: _selectedApp == 'All' ? null : _selectedApp,
    );
    if (mounted) {
      setState(() {
        _messages = rows;
        _loading = false;
      });
    }
  }

  Future<void> _confirmClearAll() async {
    final confirm = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        title: const Text('Clear Chat History'),
        content: const Text('Delete all captured notification chat messages?'),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(ctx, false),
            child: const Text('Cancel'),
          ),
          FilledButton(
            style: FilledButton.styleFrom(backgroundColor: const Color(0xFFDC2626)),
            onPressed: () => Navigator.pop(ctx, true),
            child: const Text('Clear All'),
          ),
        ],
      ),
    );
    if (confirm == true) {
      await DatabaseHelper.instance.clearChatMessages();
      await _loadMessages();
    }
  }

  @override
  Widget build(BuildContext context) {
    final filtered = _searchQuery.trim().isEmpty
        ? _messages
        : _messages.where((m) {
            final q = _searchQuery.toLowerCase();
            final sender = (m['sender'] as String? ?? '').toLowerCase();
            final msg = (m['message'] as String? ?? '').toLowerCase();
            return sender.contains(q) || msg.contains(q);
          }).toList();

    return Scaffold(
      backgroundColor: const Color(0xFFF8FAFC),
      appBar: AppBar(
        backgroundColor: Colors.white,
        foregroundColor: const Color(0xFF0F172A),
        elevation: 0.5,
        title: const Text(
          'Notification Chats',
          style: TextStyle(fontWeight: FontWeight.bold, fontSize: 18),
        ),
        actions: [
          if (_messages.isNotEmpty)
            IconButton(
              icon: const Icon(Icons.delete_sweep_outlined, color: Color(0xFFDC2626)),
              tooltip: 'Clear All',
              onPressed: _confirmClearAll,
            ),
        ],
      ),
      body: Column(
        children: [
          Container(
            color: Colors.white,
            padding: const EdgeInsets.fromLTRB(14, 8, 14, 10),
            child: Column(
              children: [
                TextField(
                  decoration: InputDecoration(
                    hintText: 'Search sender or message...',
                    prefixIcon: const Icon(Icons.search, size: 20),
                    isDense: true,
                    filled: true,
                    fillColor: const Color(0xFFF1F5F9),
                    border: OutlineInputBorder(
                      borderRadius: BorderRadius.circular(12),
                      borderSide: BorderSide.none,
                    ),
                  ),
                  onChanged: (val) => setState(() => _searchQuery = val),
                ),
                const SizedBox(height: 8),
                Row(
                  children: ['All', 'WhatsApp', 'Snapchat'].map((app) {
                    final selected = _selectedApp == app;
                    return Padding(
                      padding: const EdgeInsets.only(right: 8),
                      child: ChoiceChip(
                        label: Text(app),
                        selected: selected,
                        onSelected: (_) {
                          setState(() => _selectedApp = app);
                          _loadMessages();
                        },
                      ),
                    );
                  }).toList(),
                ),
              ],
            ),
          ),
          Expanded(
            child: _loading
                ? const Center(child: CircularProgressIndicator())
                : filtered.isEmpty
                    ? Center(
                        child: Padding(
                          padding: const EdgeInsets.all(24),
                          child: Text(
                            'No notification chat messages captured yet.\nIncoming WhatsApp & Snapchat messages will appear here when Notification Access is enabled.',
                            textAlign: TextAlign.center,
                            style: TextStyle(color: Colors.grey.shade600, fontSize: 14),
                          ),
                        ),
                      )
                    : RefreshIndicator(
                        onRefresh: _loadMessages,
                        child: ListView.separated(
                          padding: const EdgeInsets.all(12),
                          itemCount: filtered.length,
                          separatorBuilder: (_, __) => const SizedBox(height: 8),
                          itemBuilder: (context, index) {
                            final item = filtered[index];
                            final id = item['id'] as int?;
                            final appName = item['app_name'] as String? ?? 'App';
                            final sender = item['sender'] as String? ?? 'Unknown';
                            final message = item['message'] as String? ?? '';
                            final ts = item['timestamp'] as int? ?? 0;
                            final isSnap = appName.toLowerCase().contains('snapchat');
                            final dtText = ts > 0
                                ? DateFormat('dd MMM, hh:mm a').format(
                                    DateTime.fromMillisecondsSinceEpoch(ts),
                                  )
                                : '';

                            return Dismissible(
                              key: ValueKey('chat_${id ?? index}_$ts'),
                              direction: DismissDirection.endToStart,
                              background: Container(
                                alignment: Alignment.centerRight,
                                padding: const EdgeInsets.only(right: 16),
                                decoration: BoxDecoration(
                                  color: const Color(0xFFEF4444),
                                  borderRadius: BorderRadius.circular(14),
                                ),
                                child: const Icon(Icons.delete_outline, color: Colors.white),
                              ),
                              onDismissed: (_) async {
                                if (id != null) {
                                  await DatabaseHelper.instance.deleteChatMessage(id);
                                  _messages.removeWhere((m) => m['id'] == id);
                                }
                              },
                              child: Container(
                                padding: const EdgeInsets.all(12),
                                decoration: BoxDecoration(
                                  color: Colors.white,
                                  borderRadius: BorderRadius.circular(14),
                                  border: Border.all(color: Colors.grey.shade200),
                                ),
                                child: Column(
                                  crossAxisAlignment: CrossAxisAlignment.start,
                                  children: [
                                    Row(
                                      children: [
                                        Container(
                                          padding: const EdgeInsets.symmetric(horizontal: 7, vertical: 2),
                                          decoration: BoxDecoration(
                                            color: isSnap
                                                ? const Color(0xFFFEF9C3)
                                                : const Color(0xFFDCFCE7),
                                            borderRadius: BorderRadius.circular(6),
                                          ),
                                          child: Text(
                                            appName,
                                            style: TextStyle(
                                              fontSize: 11,
                                              fontWeight: FontWeight.w600,
                                              color: isSnap
                                                  ? const Color(0xFFA16207)
                                                  : const Color(0xFF16A34A),
                                            ),
                                          ),
                                        ),
                                        const SizedBox(width: 8),
                                        Expanded(
                                          child: Text(
                                            sender,
                                            maxLines: 1,
                                            overflow: TextOverflow.ellipsis,
                                            style: const TextStyle(
                                              fontWeight: FontWeight.bold,
                                              fontSize: 14,
                                              color: Color(0xFF0F172A),
                                            ),
                                          ),
                                        ),
                                        Text(
                                          dtText,
                                          style: TextStyle(
                                            fontSize: 11,
                                            color: Colors.grey.shade600,
                                          ),
                                        ),
                                      ],
                                    ),
                                    const SizedBox(height: 6),
                                    Text(
                                      message,
                                      style: const TextStyle(
                                        fontSize: 13.5,
                                        color: Color(0xFF334155),
                                      ),
                                    ),
                                  ],
                                ),
                              ),
                            );
                          },
                        ),
                      ),
          ),
        ],
      ),
    );
  }
}
