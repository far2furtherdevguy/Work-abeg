import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import 'applog.dart';
import 'engine.dart';

void _openLog(BuildContext context) {
  Navigator.of(context).push(
    MaterialPageRoute<void>(builder: (_) => const LogScreen()),
  );
}

// ======================================================================
// Home
// ======================================================================
class HomeScreen extends StatelessWidget {
  const HomeScreen({super.key});

  void _open(BuildContext context, bool sending) {
    Navigator.of(context).push(MaterialPageRoute<void>(
      builder: (_) => SessionScreen(sending: sending),
    ));
  }

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      body: SafeArea(
        child: ListView(
          padding: const EdgeInsets.all(24),
          children: [
            const SizedBox(height: 16),
            const Icon(Icons.nfc, size: 72),
            const SizedBox(height: 10),
            const Text('TouchShare',
                textAlign: TextAlign.center,
                style: TextStyle(fontSize: 32, fontWeight: FontWeight.bold)),
            const SizedBox(height: 6),
            const Text(
              'Send any file by touching two phones together.',
              textAlign: TextAlign.center,
              style: TextStyle(color: Colors.white70, fontSize: 16),
            ),
            const SizedBox(height: 28),
            _BigButton(
                icon: Icons.upload_file,
                label: 'Send',
                hint: 'Pick files, then touch the other phone',
                onTap: () => _open(context, true)),
            const SizedBox(height: 14),
            _BigButton(
                icon: Icons.download,
                label: 'Receive',
                hint: 'Open this, then touch the sending phone',
                onTap: () => _open(context, false)),
            const SizedBox(height: 24),
            const Card(
              child: Padding(
                padding: EdgeInsets.all(16),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text('Before you start',
                        style:
                            TextStyle(fontSize: 16, fontWeight: FontWeight.w600)),
                    SizedBox(height: 8),
                    _Tip(Icons.bluetooth, 'Turn on Bluetooth on both phones.'),
                    _Tip(Icons.wifi,
                        'Turn on Wi-Fi on both phones (no internet needed).'),
                    _Tip(Icons.location_on_outlined,
                        'Android 10-12: also turn on Location.'),
                    _Tip(Icons.touch_app,
                        'Receiver taps Receive first, then touch the phones back to back.'),
                  ],
                ),
              ),
            ),
            const SizedBox(height: 8),
            TextButton(
              onPressed: () => _openLog(context),
              child: const Text('Troubleshooting log'),
            ),
          ],
        ),
      ),
    );
  }
}

class _Tip extends StatelessWidget {
  final IconData icon;
  final String text;
  const _Tip(this.icon, this.text);

  @override
  Widget build(BuildContext context) {
    return Padding(
      padding: const EdgeInsets.symmetric(vertical: 4),
      child: Row(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Icon(icon, size: 18, color: Colors.tealAccent),
          const SizedBox(width: 10),
          Expanded(
              child: Text(text,
                  style: const TextStyle(fontSize: 14, color: Colors.white70))),
        ],
      ),
    );
  }
}

class _BigButton extends StatelessWidget {
  final IconData icon;
  final String label;
  final String hint;
  final VoidCallback onTap;
  const _BigButton(
      {required this.icon,
      required this.label,
      required this.hint,
      required this.onTap});

  @override
  Widget build(BuildContext context) {
    return SizedBox(
      height: 110,
      child: FilledButton.tonal(
        onPressed: onTap,
        child: Column(
          mainAxisAlignment: MainAxisAlignment.center,
          children: [
            Icon(icon, size: 36),
            const SizedBox(height: 6),
            Text(label, style: const TextStyle(fontSize: 22)),
            Text(hint,
                textAlign: TextAlign.center,
                style: const TextStyle(fontSize: 12, color: Colors.white60)),
          ],
        ),
      ),
    );
  }
}

// ======================================================================
// Technical log (only place with technical text)
// ======================================================================
class LogScreen extends StatelessWidget {
  const LogScreen({super.key});

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(
        title: const Text('Troubleshooting log'),
        actions: [
          IconButton(
            tooltip: 'Copy',
            icon: const Icon(Icons.copy),
            onPressed: () async {
              await Clipboard.setData(ClipboardData(text: AppLog.I.text));
              if (context.mounted) {
                ScaffoldMessenger.of(context).showSnackBar(
                  const SnackBar(content: Text('Log copied')),
                );
              }
            },
          ),
          IconButton(
            tooltip: 'Clear',
            icon: const Icon(Icons.delete_outline),
            onPressed: AppLog.I.clear,
          ),
        ],
      ),
      body: AnimatedBuilder(
        animation: AppLog.I,
        builder: (context, _) {
          final text = AppLog.I.text;
          return SingleChildScrollView(
            padding: const EdgeInsets.all(12),
            child: SelectableText(
              text.isEmpty ? '(empty)' : text,
              style: const TextStyle(fontFamily: 'monospace', fontSize: 11),
            ),
          );
        },
      ),
    );
  }
}

// ======================================================================
// Session (send / receive)
// ======================================================================
class SessionScreen extends StatefulWidget {
  final bool sending;
  const SessionScreen({super.key, required this.sending});

  @override
  State<SessionScreen> createState() => _SessionScreenState();
}

class _SessionScreenState extends State<SessionScreen>
    with SingleTickerProviderStateMixin {
  late final SessionController c = SessionController(widget.sending);
  late final AnimationController _pulse = AnimationController(
    vsync: this,
    duration: const Duration(milliseconds: 1400),
  )..repeat(reverse: true);

  @override
  void initState() {
    super.initState();
    c.init();
  }

  @override
  void dispose() {
    c.dispose();
    _pulse.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    return AnimatedBuilder(
      animation: c,
      builder: (context, _) {
        return Scaffold(
          appBar: AppBar(
            title: Text(widget.sending ? 'Send' : 'Receive'),
            actions: [
              IconButton(
                tooltip: 'Troubleshooting log',
                icon: const Icon(Icons.article_outlined),
                onPressed: () => _openLog(context),
              ),
            ],
          ),
          body: SafeArea(
            child: Column(
              children: [
                _stepBar(),
                Expanded(child: _body()),
              ],
            ),
          ),
        );
      },
    );
  }

  Widget _stepBar() {
    final p = c.phase;
    if (p == Phase.error || p == Phase.declined) return const SizedBox.shrink();
    final labels = widget.sending
        ? ['Choose', 'Touch', 'Connect', 'Send']
        : ['Touch', 'Connect', 'Receive'];
    int cur;
    if (widget.sending) {
      cur = p == Phase.pick
          ? 0
          : (p == Phase.starting || p == Phase.touching)
              ? 1
              : (p == Phase.connecting || p == Phase.offer)
                  ? 2
                  : p == Phase.transferring
                      ? 3
                      : 4;
    } else {
      cur = (p == Phase.starting || p == Phase.touching)
          ? 0
          : (p == Phase.connecting || p == Phase.offer)
              ? 1
              : p == Phase.transferring
                  ? 2
                  : 3;
    }
    final accent = Theme.of(context).colorScheme.primary;
    return Padding(
      padding: const EdgeInsets.fromLTRB(16, 8, 16, 4),
      child: Row(
        children: [
          for (var i = 0; i < labels.length; i++)
            Expanded(
              child: Column(
                children: [
                  CircleAvatar(
                    radius: 13,
                    backgroundColor: i < cur
                        ? Colors.green
                        : (i == cur ? accent : Colors.white24),
                    child: i < cur
                        ? const Icon(Icons.check, size: 16, color: Colors.white)
                        : Text('${i + 1}',
                            style: const TextStyle(
                                fontSize: 12, color: Colors.white)),
                  ),
                  const SizedBox(height: 4),
                  Text(labels[i],
                      style: TextStyle(
                          fontSize: 12,
                          color: i <= cur ? Colors.white : Colors.white54)),
                ],
              ),
            ),
        ],
      ),
    );
  }

  String _stageHint() {
    switch (c.stageCode) {
      case 'connecting':
        return 'Keep the two phones together.';
      case 'waiting':
        return 'The other phone needs to tap Accept.';
      case 'wifi':
        return 'This can take up to a minute. Keep both screens on.';
      case 'bluetooth':
        return 'Slower, but works without Wi-Fi.';
      default:
        return '';
    }
  }

  Widget _manualSteps() {
    return Card(
      margin: const EdgeInsets.symmetric(vertical: 6),
      child: const Padding(
        padding: EdgeInsets.all(14),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Text('Almost there - put both phones on one network',
                style: TextStyle(fontSize: 16, fontWeight: FontWeight.w600)),
            SizedBox(height: 10),
            _Tip(Icons.looks_one_outlined,
                'Turn on Wi-Fi on both phones.'),
            _Tip(Icons.looks_two_outlined,
                'Option A: connect BOTH phones to the same Wi-Fi.'),
            _Tip(Icons.looks_3_outlined,
                'Option B (no Wi-Fi around): on ONE phone turn on the Hotspot '
                '(swipe down, tap Hotspot), then on the OTHER phone open Wi-Fi '
                'and tap that hotspot.'),
            _Tip(Icons.looks_4_outlined,
                'If a phone cannot see the hotspot, set the hotspot band to '
                '2.4 GHz and the security to WPA2 (Hotspot settings).'),
            SizedBox(height: 6),
            Text(
                'That is all - TouchShare continues by itself as soon as both '
                'phones are on the same network.',
                style: TextStyle(color: Colors.white70, fontSize: 13)),
          ],
        ),
      ),
    );
  }

  Widget _help() {
    return const ExpansionTile(
      tilePadding: EdgeInsets.zero,
      leading: Icon(Icons.help_outline),
      title: Text('Not finding each other?'),
      childrenPadding: EdgeInsets.only(bottom: 8),
      children: [
        _Tip(Icons.bluetooth, 'Turn on Bluetooth on both phones.'),
        _Tip(Icons.location_on_outlined,
            'Android 10-12: turn on Location on both phones.'),
        _Tip(Icons.swap_horiz,
            'One phone must be on Send and the other on Receive.'),
        _Tip(Icons.touch_app,
            'Touch the backs of the phones together firmly, or press Connect.'),
        _Tip(Icons.refresh,
            'Still nothing: turn Bluetooth off and on, then come back.'),
      ],
    );
  }

  Widget _body() {
    switch (c.phase) {
      case Phase.pick:
        return _pick();
      case Phase.starting:
        return const Center(child: CircularProgressIndicator());
      case Phase.touching:
        return _touch();
      case Phase.connecting:
        return _connecting();
      case Phase.offer:
        return _offer();
      case Phase.transferring:
        return _transferring();
      case Phase.done:
        return _done();
      case Phase.declined:
        return _result(
          Icons.block,
          Colors.orangeAccent,
          'Transfer declined',
          'The other phone chose not to receive the files.',
        );
      case Phase.error:
        return _error();
    }
  }

  // ---------- shared bits ----------
  Widget _card(IconData icon, Color color, String text, {Widget? trailing}) {
    return Card(
      margin: const EdgeInsets.symmetric(vertical: 6),
      child: Padding(
        padding: const EdgeInsets.all(14),
        child: Row(
          children: [
            Icon(icon, color: color),
            const SizedBox(width: 12),
            Expanded(child: Text(text, style: const TextStyle(fontSize: 15))),
            if (trailing != null) trailing,
          ],
        ),
      ),
    );
  }

  Widget _fileTile(FileInfo f) {
    return ListTile(
      dense: true,
      contentPadding: EdgeInsets.zero,
      leading: const Icon(Icons.insert_drive_file_outlined),
      title: Text(f.name, maxLines: 1, overflow: TextOverflow.ellipsis),
      subtitle: Text(fmtBytes(f.size)),
    );
  }

  Widget _badge() {
    if (c.via.isEmpty) return const SizedBox.shrink();
    final fast = c.via == 'Wi-Fi';
    return Chip(
      avatar: Icon(fast ? Icons.bolt : Icons.bluetooth,
          size: 18, color: fast ? Colors.amber : Colors.lightBlueAccent),
      label: Text(fast ? 'Fast (Wi-Fi)' : 'Slow (Bluetooth)'),
    );
  }

  // ---------- pick files ----------
  Widget _pick() {
    final total = c.files.fold<int>(0, (a, f) => a + f.size);
    return Padding(
      padding: const EdgeInsets.all(16),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          const Text('1. Choose what to send',
              style: TextStyle(fontSize: 20, fontWeight: FontWeight.w600)),
          const SizedBox(height: 12),
          FilledButton.tonalIcon(
            onPressed: c.pickFiles,
            icon: const Icon(Icons.add),
            label: Text(c.files.isEmpty ? 'Add files' : 'Choose different files'),
          ),
          const SizedBox(height: 8),
          Expanded(
            child: c.files.isEmpty
                ? const Center(
                    child: Text(
                      'Photos, videos, documents, apps - any file, any size.',
                      textAlign: TextAlign.center,
                      style: TextStyle(color: Colors.white60),
                    ),
                  )
                : ListView(children: [for (final f in c.files) _fileTile(f)]),
          ),
          if (c.files.isNotEmpty)
            Padding(
              padding: const EdgeInsets.only(bottom: 8),
              child: Text('${c.files.length} file(s) - ${fmtBytes(total)}',
                  textAlign: TextAlign.center),
            ),
          FilledButton(
            onPressed: c.files.isEmpty ? null : c.startTouch,
            child: const Text('Next'),
          ),
        ],
      ),
    );
  }

  // ---------- touch ----------
  Widget _touch() {
    final near = c.nearby();
    final warns = c.warnings();
    final total = c.files.fold<int>(0, (a, f) => a + f.size);
    return ListView(
      padding: const EdgeInsets.all(20),
      children: [
        const SizedBox(height: 8),
        Center(
          child: ScaleTransition(
            scale: Tween<double>(begin: 0.88, end: 1.0).animate(
                CurvedAnimation(parent: _pulse, curve: Curves.easeInOut)),
            child: Container(
              width: 180,
              height: 180,
              decoration: const BoxDecoration(
                  shape: BoxShape.circle, color: Color(0x3326A69A)),
              child: const Icon(Icons.nfc, size: 88),
            ),
          ),
        ),
        const SizedBox(height: 16),
        Text(
          widget.sending
              ? 'Touch this phone to the receiving phone'
              : 'Touch this phone to the sending phone',
          textAlign: TextAlign.center,
          style: const TextStyle(fontSize: 20, fontWeight: FontWeight.w600),
        ),
        if (widget.sending)
          Padding(
            padding: const EdgeInsets.only(top: 6),
            child: Text('${c.files.length} file(s) ready - ${fmtBytes(total)}',
                textAlign: TextAlign.center,
                style: const TextStyle(color: Colors.white70)),
          ),
        const SizedBox(height: 20),
        for (final w in warns) _card(Icons.warning_amber, Colors.orangeAccent, w),
        if (near.isEmpty)
          _card(
            Icons.search,
            Colors.white60,
            widget.sending
                ? 'Looking for the other phone. It needs to be on the Receive screen.'
                : 'Looking for the other phone. It needs to be on the Send screen.',
          )
        else
          for (final p in near)
            _card(
              p.type == 2 ? Icons.tablet_android : Icons.smartphone,
              Colors.greenAccent,
              '${p.kind} found - ${c.distanceLabel(p.avgRssi ?? -100)}',
              trailing: FilledButton(
                onPressed: () => c.connectManually(p),
                child: const Text('Connect'),
              ),
            ),
        const SizedBox(height: 8),
        _help(),
        ExpansionTile(
          tilePadding: EdgeInsets.zero,
          title: const Text('More options'),
          children: [
            Align(
              alignment: Alignment.centerLeft,
              child: Text('How close counts as touching: ${c.threshold.round()}'),
            ),
            Slider(
              value: c.threshold,
              min: -90,
              max: -30,
              divisions: 60,
              onChanged: (v) {
                c.threshold = v;
                setState(() {});
              },
            ),
            SwitchListTile(
              contentPadding: EdgeInsets.zero,
              title: const Text('Detect touch by sound'),
              subtitle: const Text('Helps tablets. Needs media volume up.'),
              value: c.useUltra,
              onChanged: c.setUltra,
            ),
            OutlinedButton(
              onPressed: c.simulateTap,
              child: const Text('Pretend we just touched (press on both)'),
            ),
          ],
        ),
      ],
    );
  }

  // ---------- connecting ----------
  Widget _connecting() {
    final prompt = c.stageCode == 'prompt';
    final manual = c.stageCode == 'manual';
    return Center(
      child: SingleChildScrollView(
        padding: const EdgeInsets.all(24),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            const Icon(Icons.check_circle, size: 72, color: Colors.greenAccent),
            const SizedBox(height: 8),
            const Text('Phones found each other',
                style: TextStyle(fontSize: 20, fontWeight: FontWeight.w600)),
            const SizedBox(height: 28),
            const CircularProgressIndicator(),
            const SizedBox(height: 20),
            Text(c.stageMsg,
                textAlign: TextAlign.center, style: const TextStyle(fontSize: 17)),
            if (_stageHint().isNotEmpty && !manual)
              Padding(
                padding: const EdgeInsets.only(top: 6),
                child: Text(_stageHint(),
                    textAlign: TextAlign.center,
                    style: const TextStyle(color: Colors.white60, fontSize: 13)),
              ),
            if (widget.sending && c.stageCode == 'wifi')
              TextButton(
                onPressed: c.skipWay,
                child: const Text('Taking too long? Try the next way'),
              ),
            if (prompt)
              Padding(
                padding: const EdgeInsets.only(top: 16),
                child: _card(Icons.touch_app, Colors.amber,
                    'Android will ask to join a Wi-Fi network. Tap Connect.'),
              ),
            if (manual) ...[
              const SizedBox(height: 12),
              _manualSteps(),
              if (c.sending)
                TextButton(
                  onPressed: c.useBluetooth,
                  child: const Text('Skip and use Bluetooth (slower)'),
                ),
            ],
            const SizedBox(height: 24),
            TextButton(
              onPressed: () => Navigator.of(context).pop(),
              child: const Text('Cancel'),
            ),
          ],
        ),
      ),
    );
  }

  // ---------- offer ----------
  Widget _offer() {
    return Padding(
      padding: const EdgeInsets.all(16),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Text('${c.offerFrom} wants to send you',
              textAlign: TextAlign.center,
              style: const TextStyle(fontSize: 20, fontWeight: FontWeight.w600)),
          const SizedBox(height: 4),
          Text('${c.offerFiles.length} file(s) - ${fmtBytes(c.total)}',
              textAlign: TextAlign.center,
              style: const TextStyle(color: Colors.white70)),
          const SizedBox(height: 12),
          Expanded(
            child: ListView(children: [for (final f in c.offerFiles) _fileTile(f)]),
          ),
          FilledButton(
              onPressed: () => c.respond(true), child: const Text('Accept')),
          const SizedBox(height: 8),
          OutlinedButton(
              onPressed: () => c.respond(false), child: const Text('Decline')),
        ],
      ),
    );
  }

  // ---------- transferring ----------
  Widget _transferring() {
    final frac = c.total <= 0 ? 0.0 : (c.done / c.total).clamp(0.0, 1.0);
    final remaining = c.total - c.done;
    final eta = (c.speed > 1 && remaining > 0) ? (remaining / c.speed).round() : 0;
    return Center(
      child: Padding(
        padding: const EdgeInsets.all(24),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            Text(widget.sending ? 'Sending...' : 'Receiving...',
                style: const TextStyle(fontSize: 24, fontWeight: FontWeight.w600)),
            const SizedBox(height: 8),
            _badge(),
            const SizedBox(height: 20),
            LinearProgressIndicator(value: frac, minHeight: 12),
            const SizedBox(height: 14),
            Text('${(frac * 100).toStringAsFixed(0)}%',
                style: const TextStyle(fontSize: 32, fontWeight: FontWeight.bold)),
            const SizedBox(height: 4),
            Text('${fmtBytes(c.done)} of ${fmtBytes(c.total)}'),
            const SizedBox(height: 4),
            Text(
              '${fmtBytes(c.speed)}/s${eta > 0 ? "  -  about ${fmtEta(eta)} left" : ""}',
              style: const TextStyle(color: Colors.white70),
            ),
            const SizedBox(height: 14),
            if (c.curFile.isNotEmpty)
              Text('File ${c.idx} of ${c.count}: ${c.curFile}',
                  maxLines: 2,
                  textAlign: TextAlign.center,
                  overflow: TextOverflow.ellipsis,
                  style: const TextStyle(color: Colors.white70)),
            const SizedBox(height: 24),
            const Text('Keep both phones close together and the screens on.',
                textAlign: TextAlign.center,
                style: TextStyle(color: Colors.white54, fontSize: 13)),
            const SizedBox(height: 8),
            TextButton(
              onPressed: () => Navigator.of(context).pop(),
              child: const Text('Cancel'),
            ),
          ],
        ),
      ),
    );
  }

  // ---------- done ----------
  Widget _done() {
    return ListView(
      padding: const EdgeInsets.all(24),
      children: [
        const SizedBox(height: 16),
        const Icon(Icons.check_circle, size: 110, color: Colors.greenAccent),
        const SizedBox(height: 12),
        Text(
          widget.sending
              ? 'Sent ${c.sentCount} file(s)'
              : 'Received ${c.saved.length} file(s)',
          textAlign: TextAlign.center,
          style: const TextStyle(fontSize: 26, fontWeight: FontWeight.bold),
        ),
        const SizedBox(height: 6),
        Center(child: _badge()),
        if (widget.sending)
          Text(fmtBytes(c.sentBytes),
              textAlign: TextAlign.center,
              style: const TextStyle(color: Colors.white70)),
        if (!widget.sending)
          const Padding(
            padding: EdgeInsets.only(top: 4),
            child: Text(
              'Saved in your Downloads, Pictures, Movies or Music folder, inside "TouchShare".',
              textAlign: TextAlign.center,
              style: TextStyle(color: Colors.white70, fontSize: 13),
            ),
          ),
        const SizedBox(height: 16),
        if (!widget.sending)
          for (final f in c.saved)
            ListTile(
              contentPadding: EdgeInsets.zero,
              leading: const Icon(Icons.insert_drive_file_outlined),
              title: Text(f.name, maxLines: 1, overflow: TextOverflow.ellipsis),
              subtitle: Text(fmtBytes(f.size)),
              trailing: TextButton(
                onPressed: () => c.openSaved(f),
                child: const Text('Open'),
              ),
            ),
        const SizedBox(height: 16),
        FilledButton(
          onPressed: () => Navigator.of(context).pop(),
          child: const Text('Done'),
        ),
      ],
    );
  }

  // ---------- error / result ----------
  Widget _result(IconData icon, Color color, String title, String text) {
    return Center(
      child: Padding(
        padding: const EdgeInsets.all(24),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            Icon(icon, size: 80, color: color),
            const SizedBox(height: 16),
            Text(title,
                textAlign: TextAlign.center,
                style: const TextStyle(fontSize: 22, fontWeight: FontWeight.w600)),
            const SizedBox(height: 8),
            Text(text, textAlign: TextAlign.center, style: const TextStyle(fontSize: 16)),
            const SizedBox(height: 24),
            FilledButton(onPressed: c.retry, child: const Text('Try again')),
            const SizedBox(height: 8),
            TextButton(
              onPressed: () => Navigator.of(context).pop(),
              child: const Text('Back'),
            ),
          ],
        ),
      ),
    );
  }

  Widget _error() {
    return Center(
      child: SingleChildScrollView(
        padding: const EdgeInsets.all(24),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            const Icon(Icons.error_outline, size: 80, color: Colors.redAccent),
            const SizedBox(height: 16),
            const Text("That didn't work",
                style: TextStyle(fontSize: 22, fontWeight: FontWeight.w600)),
            const SizedBox(height: 8),
            Text(c.error,
                textAlign: TextAlign.center, style: const TextStyle(fontSize: 16)),
            const SizedBox(height: 16),
            if (!c.permissionIssue)
              const Card(
                child: Padding(
                  padding: EdgeInsets.all(14),
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Text('What you can try',
                          style: TextStyle(
                              fontSize: 15, fontWeight: FontWeight.w600)),
                      SizedBox(height: 6),
                      _Tip(Icons.bluetooth, 'Bluetooth and Wi-Fi are on on both phones.'),
                      _Tip(Icons.touch_app, 'The phones are touching and close together.'),
                      _Tip(Icons.system_update, 'Both phones have the same version of the app.'),
                      _Tip(Icons.refresh, 'Still failing: turn Bluetooth off and on, then Try again.'),
                    ],
                  ),
                ),
              )
            else
              const Card(
                child: Padding(
                  padding: EdgeInsets.all(14),
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Text('How to fix it',
                          style: TextStyle(
                              fontSize: 15, fontWeight: FontWeight.w600)),
                      SizedBox(height: 6),
                      _Tip(Icons.settings, 'Tap Open app settings below.'),
                      _Tip(Icons.security, 'Open Permissions and allow Nearby devices (or Location), and Microphone.'),
                      _Tip(Icons.arrow_back, 'Come back and tap Try again.'),
                    ],
                  ),
                ),
              ),
            const SizedBox(height: 20),
            FilledButton(onPressed: c.retry, child: const Text('Try again')),
            if (c.permissionIssue)
              TextButton(
                onPressed: c.openSettings,
                child: const Text('Open app settings'),
              ),
            TextButton(
              onPressed: () => _openLog(context),
              child: const Text('View details'),
            ),
            TextButton(
              onPressed: () => Navigator.of(context).pop(),
              child: const Text('Back'),
            ),
          ],
        ),
      ),
    );
  }
}
