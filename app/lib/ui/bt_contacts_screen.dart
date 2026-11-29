// "Danh bạ qua Bluetooth" — pull contacts from an OLD phone (no app needed there) like Honor's Bluetooth import.
// Android only: iOS gives apps no Bluetooth phonebook (PBAP) client API. NOT TESTED ON DEVICES.
import 'dart:async';

import 'package:flutter/material.dart';
import 'package:ptp_platform/ptp_platform.dart';

import '../app/diag_log.dart';
import '../l10n/strings.dart';
import 'clay.dart';

class BtContactsScreen extends StatefulWidget {
  const BtContactsScreen({super.key});

  @override
  State<BtContactsScreen> createState() => _BtContactsScreenState();
}

class _BtContactsScreenState extends State<BtContactsScreen> with WidgetsBindingObserver {
  List<Map<String, Object?>> _devices = const [];
  bool _btOn = true;
  bool _supported = true;
  String? _busyAddress; // pulling from this device
  String? _error;
  String? _path;
  int _count = 0;
  bool _imported = false;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    unawaited(_refresh());
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    if (_busyAddress != null) unawaited(PtpPlatform.btCancel());
    super.dispose();
  }

  // Back from system Bluetooth settings (user paired the old phone): list again.
  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed) unawaited(_refresh());
  }

  Future<void> _refresh() async {
    try {
      final perm = await PtpPlatform.requestPermission('bluetooth', forImport: false);
      final st = await PtpPlatform.btState();
      final devs = perm == 'granted' && st['enabled'] == true ? await PtpPlatform.btBonded() : const <Map<String, Object?>>[];
      if (!mounted) return;
      setState(() {
        _supported = st['supported'] == true;
        _btOn = st['enabled'] == true;
        _devices = devs;
        if (perm != 'granted') _error = 'BT_PERMISSION';
      });
    } catch (_) {
      if (mounted) setState(() => _supported = false);
    }
  }

  Future<void> _pull(String address) async {
    setState(() {
      _busyAddress = address;
      _error = null;
      _path = null;
      _imported = false;
    });
    final r = await PtpPlatform.btPullContacts(address);
    if (!mounted) return;
    final err = r['error'] as String?;
    DiagLog.instance.event('bt_contacts', {
      'status': err == null ? 'pulled' : 'failed',
      'code': err,
      'count': r['count'],
    }); // counts and codes only, never names or numbers
    setState(() {
      _busyAddress = null;
      _error = err ?? ((r['count'] as int? ?? 0) == 0 ? 'BT_EMPTY' : null);
      _path = r['path'] as String?;
      _count = r['count'] as int? ?? 0;
    });
  }

  Future<void> _import() async {
    final path = _path;
    if (path == null) return;
    final r = await PtpPlatform.importContactsFile(path);
    DiagLog.instance.event('bt_contacts', {'status': r.status, 'count': _count});
    if (mounted) setState(() => _imported = true);
  }

  String _errText(String code) {
    final t = S.t('bt_err_$code');
    return t == 'bt_err_$code' ? S.t('bt_err_generic', {'code': code}) : t;
  }

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      backgroundColor: Clay.bg,
      appBar: AppBar(backgroundColor: Clay.bg, title: Text(S.t('bt_title'))),
      body: ListView(padding: const EdgeInsets.fromLTRB(20, 4, 20, 28), children: [
        ClayNote(text: S.t('bt_intro'), icon: Icons.bluetooth_rounded),
        const SizedBox(height: 16),
        if (!_supported)
          ClayNote(text: S.t('bt_unsupported'), icon: Icons.bluetooth_disabled_rounded)
        else ...[
          ClayStep(S.t('bt_step1')),
          const SizedBox(height: 8),
          ClayButton(onPressed: () => unawaited(PtpPlatform.btSettings()), icon: Icons.settings_bluetooth_rounded, label: S.t('bt_open_settings')),
          if (!_btOn) ...[
            const SizedBox(height: 8),
            ClayNote(text: S.t('bt_err_BT_OFF'), icon: Icons.bluetooth_disabled_rounded),
          ],
          const SizedBox(height: 20),
          ClayStep(S.t('bt_step2')),
          const SizedBox(height: 8),
          if (_devices.isEmpty)
            Text(S.t('bt_no_devices'), style: const TextStyle(fontSize: 14, color: Clay.sub, height: 1.4)),
          for (final d in _devices)
            Padding(
              padding: const EdgeInsets.only(bottom: 10),
              child: ClaySurface(
                radius: 20,
                depth: 5,
                padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 12),
                onTap: _busyAddress == null ? () => _pull(d['address']! as String) : null,
                child: Row(children: [
                  const Icon(Icons.smartphone_rounded, color: Clay.accent),
                  const SizedBox(width: 12),
                  Expanded(
                      child: Text('${d['name']}',
                          style: const TextStyle(fontSize: 15, fontWeight: FontWeight.w700),
                          maxLines: 1,
                          overflow: TextOverflow.ellipsis)),
                  if (_busyAddress == d['address'])
                    const SizedBox(width: 20, height: 20, child: CircularProgressIndicator(strokeWidth: 2))
                  else
                    const Icon(Icons.download_rounded, color: Clay.sub),
                ]),
              ),
            ),
          if (_busyAddress != null) ...[
            const SizedBox(height: 6),
            ClayNote(text: S.t('bt_allow_on_old'), icon: Icons.touch_app_rounded),
          ],
          if (_error != null) ...[
            const SizedBox(height: 10),
            ClayNote(text: _errText(_error!), icon: Icons.error_outline_rounded),
          ],
          if (_path != null) ...[
            const SizedBox(height: 16),
            ClayStep(S.t('bt_step3')),
            const SizedBox(height: 8),
            Text(S.t('bt_got', {'n': _count}), style: const TextStyle(fontSize: 16, fontWeight: FontWeight.w700)),
            const SizedBox(height: 10),
            ClayPrimaryButton(onPressed: _import, icon: Icons.contacts_rounded, label: S.t('bt_import')),
            if (_imported) ...[
              const SizedBox(height: 8),
              Text(S.t('bt_import_hint'), style: const TextStyle(fontSize: 13, color: Clay.sub, height: 1.4)),
            ],
          ],
          const SizedBox(height: 26),
          ClayNote(text: S.t('bt_fallback'), icon: Icons.ios_share_rounded),
        ],
      ]),
    );
  }
}
