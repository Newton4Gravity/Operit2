// ignore_for_file: file_names

import 'dart:async';

import 'package:file_selector/file_selector.dart';
import 'package:flutter/material.dart';

import 'DevBoxChannel.dart';

/// S2 Dev Box settings panel: start/stop, daemon + pairing status, restart
/// count, pairing-state import, and a bounded log tail. The supervised
/// child is the musegadget daemon inside the Ubuntu PRoot rootfs; see
/// docs/pixel-devbox-s2.md.
class DevBoxSettingsPanel extends StatefulWidget {
  const DevBoxSettingsPanel({super.key, this.channel = const DevBoxChannel()});

  final DevBoxChannel channel;

  @override
  State<DevBoxSettingsPanel> createState() => _DevBoxSettingsPanelState();
}

class _DevBoxSettingsPanelState extends State<DevBoxSettingsPanel>
    with WidgetsBindingObserver {
  // Mirrors the native MAX_STATE_FILE_BYTES limit in DevBoxSupervisor.
  static const int _maxStateFileBytes = 1024 * 1024;

  static const Set<String> _stateFileNames = <String>{
    'identity.json',
    'pairing.json',
    'sdk_token',
  };

  Map<String, dynamic> _status = <String, dynamic>{};
  String _logs = '';
  bool _busy = false;
  String? _error;
  Timer? _pollTimer;
  bool _polling = false;
  bool _appVisible = true;
  final ScrollController _logScroll = ScrollController();

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _refresh();
    // Live log tail: poll while the panel is mounted and the app is in
    // the foreground; paused in background/dispose to avoid wakeups.
    _pollTimer = Timer.periodic(
      const Duration(seconds: 2),
      (_) => _poll(),
    );
  }

  @override
  void dispose() {
    _pollTimer?.cancel();
    WidgetsBinding.instance.removeObserver(this);
    _logScroll.dispose();
    super.dispose();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    _appVisible = state == AppLifecycleState.resumed;
    if (_appVisible) _poll();
  }

  Future<void> _poll() async {
    if (!_appVisible || _polling || _busy || !mounted) return;
    _polling = true;
    try {
      final status = await widget.channel.status();
      final logs = await widget.channel.logs();
      if (!mounted) return;
      final wasPinned = !_logScroll.hasClients ||
          _logScroll.position.pixels >=
              _logScroll.position.maxScrollExtent - 24;
      if (logs != _logs || status.toString() != _status.toString()) {
        setState(() {
          _status = status;
          _logs = logs;
        });
        if (wasPinned) {
          WidgetsBinding.instance.addPostFrameCallback((_) {
            if (_logScroll.hasClients) {
              _logScroll.jumpTo(_logScroll.position.maxScrollExtent);
            }
          });
        }
      }
    } catch (_) {
      // Transient channel errors during engine restart: next poll retries.
    } finally {
      _polling = false;
    }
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
      // Bottom-first: without this the initial load leaves the view at
      // offset 0 and _poll's wasPinned check never enables the live tail.
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (mounted && _logScroll.hasClients) {
          _logScroll.jumpTo(_logScroll.position.maxScrollExtent);
        }
      });
    } catch (error) {
      if (!mounted) return;
      setState(() => _error = '$error');
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _setRunning(bool running) async {
    await _run(() => running ? widget.channel.start() : widget.channel.stop());
  }

  Future<void> _run(Future<Map<String, dynamic>> Function() action) async {
    setState(() {
      _busy = true;
      _error = null;
    });
    try {
      final status = await action();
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

  Future<void> _importStateFiles() async {
    // Mark busy before the picker backgrounds the app: pauses the 2s
    // status/log poll while DocumentsUI is foreground, so no channel
    // work runs against a backgrounded engine during the pick.
    setState(() { _busy = true; _error = null; });
    final List<XFile> picked;
    try {
      picked = await openFiles();
    } catch (error) {
      if (mounted) setState(() { _busy = false; _error = 'File picker failed: $error'; });
      return;
    }
    if (mounted) setState(() => _busy = false);
    if (picked.isEmpty || !mounted) return;
    final files = <String, List<int>>{};
    for (final file in picked) {
      // Downloads/extractors rename duplicates ('identity.json (1)');
      // accept only the exact canonical name, that duplicate pattern, or
      // 'sdk_token.txt'. A prefix match would also take backups such as
      // 'identity.json.bak' and could overwrite the real file.
      String? canonical;
      for (final n in _stateFileNames) {
        if (file.name == n ||
            RegExp('^${RegExp.escape(n)} \\(\\d+\\)\$').hasMatch(file.name) ||
            (n == 'sdk_token' && file.name == 'sdk_token.txt')) {
          canonical = n;
          break;
        }
      }
      if (canonical != null) {
        // Check size before reading so an oversized accidental pick shows
        // the validation error instead of loading the whole file.
        final size = await file.length();
        if (!mounted) return;
        if (size > _maxStateFileBytes) {
          setState(() {
            _error =
                '${file.name} is larger than 1 MiB and cannot be a '
                'pairing state file.';
          });
          return;
        }
        files[canonical] = await file.readAsBytes();
        if (!mounted) return;
      }
    }
    if (files.isEmpty) {
      setState(() {
        _error =
            'Pick identity.json, pairing.json, and sdk_token together '
            'from the pairing machine export (or paste the SDK token '
            'first, then pick the two JSON files).';
      });
      return;
    }
    final missing = _stateFileNames.difference(files.keys.toSet());
    // Documented alternative route: two JSON files plus a token already
    // pasted locally, which the native side retains.
    final twoJsonWithLocalToken =
        missing.length == 1 &&
        missing.contains('sdk_token') &&
        _status['hasSdkToken'] == true;
    if (missing.isNotEmpty && !twoJsonWithLocalToken) {
      // Partial state (e.g. token only) cannot pair; make the user say so
      // instead of landing it silently; the native side rejects it too.
      await showDialog<void>(
        context: context,
        builder: (context) => AlertDialog(
          title: const Text('Incomplete pairing state'),
          content: Text(
            'Missing: ${missing.join(', ')}. Import all three files '
            '(identity.json, pairing.json, sdk_token) together, or '
            'paste the SDK token first and then import the two JSON '
            'files.',
          ),
          actions: <Widget>[
            TextButton(
              onPressed: () => Navigator.of(context).pop(),
              child: const Text('OK'),
            ),
          ],
        ),
      );
      return;
    }
    await _run(() => widget.channel.importState(files));
  }

  Future<void> _importFromFolder() async {
    // Busy before the folder picker backgrounds the app, same poll
    // pause as the file picker. Native side scans the granted folder
    // for identity.json / pairing.json / sdk_token and imports.
    await _run(() => widget.channel.importFromFolder());
  }

  Future<void> _pasteSdkToken() async {
    final controller = TextEditingController();
    final token = await showDialog<String>(
      context: context,
      builder: (context) => AlertDialog(
        title: const Text('Paste SDK token'),
        content: TextField(
          controller: controller,
          obscureText: true,
          autocorrect: false,
          enableSuggestions: false,
          decoration: const InputDecoration(
            hintText: 'mgst_...',
            helperText: 'From gadgets.muse.ai. Stored only on this phone.',
          ),
        ),
        actions: <Widget>[
          TextButton(
            onPressed: () => Navigator.of(context).pop(),
            child: const Text('Cancel'),
          ),
          TextButton(
            onPressed: () => Navigator.of(context).pop(controller.text),
            child: const Text('Save'),
          ),
        ],
      ),
    );
    controller.dispose();
    if (token == null || token.trim().isEmpty || !mounted) return;
    await _run(() => widget.channel.setSdkToken(token));
  }

  Future<void> _clearState() async {
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (context) => AlertDialog(
        title: const Text('Clear pairing state?'),
        content: const Text(
          'Deletes identity.json, pairing.json, and sdk_token from this '
          'phone. The daemon restarts unpaired. Re-pairing needs the '
          'pair-elsewhere export again.',
        ),
        actions: <Widget>[
          TextButton(
            onPressed: () => Navigator.of(context).pop(false),
            child: const Text('Cancel'),
          ),
          TextButton(
            onPressed: () => Navigator.of(context).pop(true),
            child: const Text('Clear'),
          ),
        ],
      ),
    );
    if (confirmed != true || !mounted) return;
    await _run(widget.channel.clearState);
  }

  @override
  Widget build(BuildContext context) {
    final desiredRunning = _status['desiredRunning'] == true;
    final running = _status['running'] == true;
    final restartCount = _status['restartCount'] ?? 0;
    final lastExitCode = _status['lastExitCode'];
    final lastError = _status['lastError'];
    final paired = _status['paired'] == true;
    final nodeId = _status['nodeId'];
    final hasIdentity = _status['hasIdentity'] == true;
    final hasSdkToken = _status['hasSdkToken'] == true;
    final hasPairing = _status['hasPairing'] == true;
    final bootstrapInProgress = _status['bootstrapInProgress'] == true;
    final batteryUnrestricted =
        _status['batteryOptimizationIgnored'] == true;
    final rootfsPath = _status['rootfsPath'];

    final pairingText = paired
        ? 'Paired${nodeId != null ? ' as $nodeId' : ''}'
        : 'Not paired';
    String presence(String name, bool present) =>
        '$name: ${present ? 'present' : 'missing'}';
    final stateFilesText = <String>[
      presence('identity.json', hasIdentity),
      presence('pairing.json', hasPairing),
      presence('sdk_token', hasSdkToken),
    ].join(' · ');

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
                    'Pixel Dev Box (S2 musegadget)',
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
              'Supervises the musegadget daemon inside the Ubuntu PRoot '
              'rootfs. First start installs musegadget (needs network). '
              'Pairing state is imported from a pair-elsewhere export.',
            ),
            SwitchListTile(
              contentPadding: EdgeInsets.zero,
              title: const Text('Keep Dev Box running'),
              subtitle: Text(
                running
                    ? 'Daemon running · restarts: $restartCount'
                    : 'Daemon stopped · restarts: $restartCount',
              ),
              value: desiredRunning,
              onChanged: _busy ? null : _setRunning,
            ),
            Text(pairingText),
            Text(stateFilesText, style: const TextStyle(fontSize: 12)),
            if (bootstrapInProgress)
              const Text(
                'Installing musegadget (first run) — state changes apply '
                'when it finishes; do not force-stop the app.',
                style: TextStyle(fontSize: 12),
              ),
            if (desiredRunning && !batteryUnrestricted)
              const Text(
                'Battery optimization is on for this app — Android may '
                'kill the daemon in the background. Set Operit battery '
                'to Unrestricted in system settings.',
                style: TextStyle(fontSize: 12),
              ),
            if (rootfsPath != null)
              Text(
                'Rootfs: $rootfsPath',
                style: const TextStyle(fontSize: 12),
              ),
            const SizedBox(height: 8),
            Wrap(
              spacing: 8,
              runSpacing: 8,
              children: <Widget>[
                OutlinedButton(
                  onPressed: _busy ? null : _importFromFolder,
                  child: const Text('Import from folder'),
                ),
                OutlinedButton(
                  onPressed: _busy ? null : _importStateFiles,
                  child: const Text('Import state files'),
                ),
                OutlinedButton(
                  onPressed: _busy ? null : _pasteSdkToken,
                  child: const Text('Paste SDK token'),
                ),
                OutlinedButton(
                  onPressed: _busy ? null : _clearState,
                  child: const Text('Clear state'),
                ),
              ],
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
              'Log tail (live)',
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
                controller: _logScroll,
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
