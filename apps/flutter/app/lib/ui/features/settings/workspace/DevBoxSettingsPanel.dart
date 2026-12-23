// ignore_for_file: file_names

import 'package:flutter/material.dart';

import 'DevBoxChannel.dart';

/// Minimal S1 Dev Box settings panel: start/stop, status, restart count,
/// and a bounded log tail. The supervised child is still a dummy heartbeat;
/// see docs/pixel-devbox-s1.md.
class DevBoxSettingsPanel extends StatefulWidget {
  const DevBoxSettingsPanel({super.key, this.channel = const DevBoxChannel()});

  final DevBoxChannel channel;

  @override
  State<DevBoxSettingsPanel> createState() => _DevBoxSettingsPanelState();
}

class _DevBoxSettingsPanelState extends State<DevBoxSettingsPanel> {
  Map<String, dynamic> _status = <String, dynamic>{};
  String _logs = '';
  bool _busy = false;
  String? _error;

  @override
  void initState() {
    super.initState();
    _refresh();
  }

  Future<void> _refresh() async {
    setState(() {
      _busy = true;
      _error = null;
    });
    try {
      final status = await widget.channel.status();
      final logs = await widget.channel.logs();
      if (!mounted) return;
      setState(() {
        _status = status;
        _logs = logs;
      });
    } catch (error) {
      if (!mounted) return;
      setState(() => _error = '$error');
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _setRunning(bool running) async {
    setState(() {
      _busy = true;
      _error = null;
    });
    try {
      final status =
          running ? await widget.channel.start() : await widget.channel.stop();
      final logs = await widget.channel.logs();
      if (!mounted) return;
      setState(() {
        _status = status;
        _logs = logs;
      });
    } catch (error) {
      if (!mounted) return;
      setState(() => _error = '$error');
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    final desiredRunning = _status['desiredRunning'] == true;
    final running = _status['running'] == true;
    final restartCount = _status['restartCount'] ?? 0;
    final lastExitCode = _status['lastExitCode'];
    final lastError = _status['lastError'];

    return Card(
      margin: const EdgeInsets.only(bottom: 10),
      child: Padding(
        padding: const EdgeInsets.fromLTRB(16, 12, 16, 16),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: <Widget>[
            Row(
              children: <Widget>[
                const Icon(Icons.developer_board_outlined),
                const SizedBox(width: 10),
                const Expanded(
                  child: Text(
                    'Pixel Dev Box (S1 supervisor)',
                    style: TextStyle(fontSize: 15, fontWeight: FontWeight.w600),
                  ),
                ),
                IconButton(
                  tooltip: 'Refresh',
                  onPressed: _busy ? null : _refresh,
                  icon: const Icon(Icons.refresh),
                ),
              ],
            ),
            const SizedBox(height: 4),
            const Text(
              'Supervises a dummy heartbeat child to prove foreground-service, '
              'boot-restart, status, and log plumbing. No PRoot or Muse '
              'gadget daemon yet.',
            ),
            SwitchListTile(
              contentPadding: EdgeInsets.zero,
              title: const Text('Keep Dev Box running'),
              subtitle: Text(
                running
                    ? 'Child running · restarts: $restartCount'
                    : 'Child stopped · restarts: $restartCount',
              ),
              value: desiredRunning,
              onChanged: _busy ? null : _setRunning,
            ),
            if (lastExitCode != null) Text('Last exit code: $lastExitCode'),
            if (lastError != null) Text('Last error: $lastError'),
            if (_error != null)
              Text(
                _error!,
                style: TextStyle(color: Theme.of(context).colorScheme.error),
              ),
            const SizedBox(height: 8),
            const Text(
              'Log tail',
              style: TextStyle(fontWeight: FontWeight.w600),
            ),
            const SizedBox(height: 4),
            Container(
              width: double.infinity,
              constraints: const BoxConstraints(maxHeight: 180),
              padding: const EdgeInsets.all(8),
              decoration: BoxDecoration(
                color: Theme.of(context).colorScheme.surfaceContainerHighest,
                borderRadius: BorderRadius.circular(8),
              ),
              child: SingleChildScrollView(
                reverse: true,
                child: SelectableText(
                  _logs.isEmpty ? '(no log yet)' : _logs,
                  style: const TextStyle(fontFamily: 'monospace', fontSize: 11),
                ),
              ),
            ),
          ],
        ),
      ),
    );
  }
}
