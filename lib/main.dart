import 'dart:async';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

// Hosted Privacy Policy URL (GitHub Pages: lokeshwaranNagarajan-tech/recovery-sentinel-privacy)
const String kPrivacyPolicyUrl =
    'https://lokeshwarannagarajan-tech.github.io/recovery-sentinel-privacy/privacy-policy.html';

void main() {
  WidgetsFlutterBinding.ensureInitialized();
  runApp(const RecoverySentinelApp());
}

class RecoverySentinelApp extends StatelessWidget {
  const RecoverySentinelApp({super.key});

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      title: 'Recovery Sentinel',
      debugShowCheckedModeBanner: false,
      theme: ThemeData.dark().copyWith(
        scaffoldBackgroundColor: const Color(0xFF060911),
        colorScheme: const ColorScheme.dark(
          primary: Color(0xFF00E5FF),
          secondary: Color(0xFF00E676),
          surface: Color(0xFF0D1424),
        ),
      ),
      home: const RootSentinelShell(),
    );
  }
}

class RootSentinelShell extends StatefulWidget {
  const RootSentinelShell({super.key});

  @override
  State<RootSentinelShell> createState() => _RootSentinelShellState();
}

class _RootSentinelShellState extends State<RootSentinelShell>
    with WidgetsBindingObserver {
  static const MethodChannel _nativeChannel = MethodChannel(
    'com.antitheft.tracker/native',
  );
  static const EventChannel _eventsChannel = EventChannel(
    'com.antitheft.tracker/events',
  );
  static const int _maxLogEntries = 150;

  final TextEditingController _emailController = TextEditingController();
  final TextEditingController _customPhoneController = TextEditingController();

  int _navIndex = 0; // 0: Home, 1: Features, 2: Logs
  String _boundEmail = '';
  String _deviceId = '';
  String? _loginError;
  bool _deviceIdUnlocked = false;
  bool _isLoggedIn = false;
  bool _busy = false;

  bool _fakeShutdownOn = false;
  bool _location30sOn = false;
  bool _heartbeatActive = false;
  bool _phoneStatusOn = false;
  bool _frontCameraOn = false;
  bool _extremeOfflinePhotoSmsOn = false;
  bool _disclosureAccepted = false;
  bool _isFullAdminFlavor = true;
  Map<String, bool> _consentStates = {};

  bool _credentialLocked = false;
  bool _unlockPromptInFlight = false;
  bool _inSystemFlow = false;
  bool _needsUnlockOnResume = false;
  String? _lockGateMessage;

  List<String> _customNumbers = [];
  List<String> _logs = [];

  StreamSubscription<dynamic>? _eventSub;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _bootstrap();
    _eventSub = _eventsChannel.receiveBroadcastStream().listen((dynamic event) {
      if (!mounted) return;
      String msg = '';
      if (event is Map) {
        msg = event['message']?.toString() ?? '';
      } else if (event is String) {
        msg = event;
      }
      if (msg.isNotEmpty) {
        setState(() {
          _logs.insert(0, msg);
          if (_logs.length > _maxLogEntries) {
            _logs.removeRange(_maxLogEntries, _logs.length);
          }
        });
      }
    }, onError: (_) {});
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    _eventSub?.cancel();
    _emailController.dispose();
    _customPhoneController.dispose();
    super.dispose();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.paused) {
      if (_isLoggedIn && !_inSystemFlow) {
        _needsUnlockOnResume = true;
      }
      if (!_heartbeatActive) {
        _stopIdleTrackingServices();
      }
    } else if (state == AppLifecycleState.detached) {
      if (!_heartbeatActive) {
        _stopIdleTrackingServices();
      }
    } else if (state == AppLifecycleState.resumed) {
      if (_isLoggedIn) {
        _handleAppResumed();
      } else {
        _checkPendingPairingDeepLink();
      }
    }
  }

  Future<void> _handleAppResumed() async {
    await _syncHeartbeatState();
    if (!mounted || !_isLoggedIn || _inSystemFlow) return;
    if (_credentialLocked || _needsUnlockOnResume) {
      _needsUnlockOnResume = false;
      setState(() => _credentialLocked = true);
      await _promptAppUnlock();
    }
  }

  Future<void> _promptAppUnlock() async {
    if (!mounted || !_isLoggedIn || _unlockPromptInFlight) return;
    _unlockPromptInFlight = true;
    try {
      final ok = await _authenticateBiometric(
        title: 'Unlock Recovery Sentinel',
        reason: 'Verify Pattern, PIN, or Fingerprint to continue',
      );
      if (!mounted) return;
      setState(() {
        _credentialLocked = !ok;
        _lockGateMessage = ok
            ? null
            : 'Verification cancelled or failed. Pattern, PIN, or Fingerprint is required.';
      });
    } finally {
      _unlockPromptInFlight = false;
    }
  }

  Future<void> _syncHeartbeatState() async {
    try {
      final featRaw = await _nativeChannel.invokeMethod<dynamic>(
        'getFeatureStates',
      );
      if (!mounted || featRaw is! Map) return;
      final unlockReq = featRaw['fakeShutdownUnlockRequired'] == true;
      setState(() {
        _heartbeatActive = featRaw['heartbeatActive'] == true;
        _location30sOn = featRaw['location30s'] == true;
        _fakeShutdownOn = featRaw['fakeShutdown'] == true;
        _phoneStatusOn = featRaw['phoneStatus'] == true;
        _frontCameraOn = featRaw['frontCamera'] == true;
        _extremeOfflinePhotoSmsOn = featRaw['extremeOfflinePhotoSms'] == true;
        _disclosureAccepted = featRaw['disclosureAccepted'] == true;
        _isFullAdminFlavor = featRaw['isFullAdminFlavor'] != false;
        _consentStates = _toBoolMap(featRaw['consentStates']);
        final refreshedId = featRaw['deviceId']?.toString() ?? '';
        if (refreshedId.isNotEmpty) {
          _deviceId = refreshedId;
        }
        if (unlockReq && _isLoggedIn) {
          _credentialLocked = true;
        }
      });
      if (_isFullAdminFlavor && _isLoggedIn) {
        await _nativeChannel.invokeMethod<dynamic>('pollDeviceCommands');
      }
    } catch (_) {}
  }

  Future<void> _stopIdleTrackingServices() async {
    try {
      await _nativeChannel.invokeMethod<dynamic>('stopIdleTrackingServices');
    } catch (_) {}
  }

  List<String> _toStringList(dynamic raw) {
    if (raw is List) {
      return raw.map((e) => e.toString()).where((s) => s.isNotEmpty).toList();
    }
    return [];
  }

  Map<String, bool> _toBoolMap(dynamic raw) {
    final map = <String, bool>{};
    if (raw is Map) {
      raw.forEach((k, v) {
        map[k.toString()] = v == true;
      });
    }
    return map;
  }

  void _showSnack(String msg) {
    if (!mounted || msg.isEmpty) return;
    ScaffoldMessenger.of(context)
      ..hideCurrentSnackBar()
      ..showSnackBar(
        SnackBar(
          content: Text(msg, style: const TextStyle(fontSize: 12.5)),
          behavior: SnackBarBehavior.floating,
          backgroundColor: const Color(0xFF132238),
          duration: const Duration(seconds: 2),
        ),
      );
  }

  String _formatChannelError(Object error, String fallback) {
    if (error is PlatformException) {
      final msg = error.message;
      if (msg != null && msg.isNotEmpty) return msg;
    } else if (error is MissingPluginException) {
      return error.message ?? fallback;
    }
    return fallback;
  }

  Future<void> _bootstrap() async {
    try {
      final deviceIdRaw = await _nativeChannel.invokeMethod<dynamic>(
        'getDeviceId',
      );
      final emailRaw = await _nativeChannel.invokeMethod<dynamic>(
        'getBoundEmail',
      );
      final featRaw = await _nativeChannel.invokeMethod<dynamic>(
        'getFeatureStates',
      );
      final numsRaw = await _nativeChannel.invokeMethod<dynamic>(
        'getCustomNumbers',
      );
      final logsRaw = await _nativeChannel.invokeMethod<dynamic>(
        'getPersistedLogs',
      );

      final email = emailRaw?.toString() ?? '';
      final featMap = featRaw is Map ? featRaw : const <dynamic, dynamic>{};
      final resolvedDeviceId = (deviceIdRaw?.toString() ?? '').trim().isNotEmpty
          ? deviceIdRaw.toString().trim()
          : (featMap['deviceId']?.toString() ?? '');
      final unlockRequired = featMap['fakeShutdownUnlockRequired'] == true;

      if (!mounted) return;
      setState(() {
        _deviceId = resolvedDeviceId;
        _boundEmail = email;
        _isLoggedIn = email.isNotEmpty;
        _fakeShutdownOn = featMap['fakeShutdown'] == true;
        _location30sOn = featMap['location30s'] == true;
        _heartbeatActive = featMap['heartbeatActive'] == true;
        _phoneStatusOn = featMap['phoneStatus'] == true;
        _frontCameraOn = featMap['frontCamera'] == true;
        _extremeOfflinePhotoSmsOn = featMap['extremeOfflinePhotoSms'] == true;
        _disclosureAccepted = featMap['disclosureAccepted'] == true;
        _isFullAdminFlavor = featMap['isFullAdminFlavor'] != false;
        _consentStates = _toBoolMap(featMap['consentStates']);
        _customNumbers = _toStringList(numsRaw);
        _logs = _toStringList(logsRaw).take(_maxLogEntries).toList();
        _credentialLocked = email.isNotEmpty && unlockRequired;
      });
      if (_isLoggedIn && _isFullAdminFlavor) {
        try {
          await _nativeChannel.invokeMethod<dynamic>('pollDeviceCommands');
        } catch (_) {}
      }
      if (_isLoggedIn && _credentialLocked) {
        WidgetsBinding.instance.addPostFrameCallback((_) {
          if (mounted && _isLoggedIn && _credentialLocked) {
            _promptAppUnlock();
          }
        });
      } else if (!_isLoggedIn) {
        await _checkPendingPairingDeepLink();
      }
    } catch (e) {
      _showSnack(_formatChannelError(e, 'Init failed'));
    }
  }

  String _maskDeviceId(String id) {
    if (id.isEmpty) return 'Resolving...';
    if (id.length <= 8) return '••••••••';
    final prefix = id.startsWith('WD-') ? 'WD-' : id.substring(0, 3);
    return '$prefix•••••••${id.substring(id.length - 4)}';
  }

  Future<bool> _authenticateBiometric({
    required String title,
    required String reason,
  }) async {
    _inSystemFlow = true;
    try {
      final ok = await _nativeChannel.invokeMethod<bool>(
        'authenticateBiometric',
        {'title': title, 'reason': reason, 'subtitle': reason},
      );
      if (ok != true) {
        _showSnack('Phone fingerprint, pattern, or PIN verification required.');
        return false;
      }
      _needsUnlockOnResume = false;
      return true;
    } catch (e) {
      _showSnack(_formatChannelError(e, 'Biometric authentication failed'));
      return false;
    } finally {
      Future<void>.delayed(const Duration(milliseconds: 350), () {
        _inSystemFlow = false;
      });
    }
  }

  Future<void> _toggleRevealDeviceId() async {
    if (_deviceIdUnlocked) {
      setState(() => _deviceIdUnlocked = false);
      return;
    }
    final ok = await _authenticateBiometric(
      title: 'Reveal Immutable Device ID',
      reason: 'Use fingerprint, pattern, or PIN to view full Device ID',
    );
    if (!mounted || !ok) return;
    setState(() => _deviceIdUnlocked = true);
  }

  Future<void> _copyDeviceIdWithBiometric() async {
    if (_deviceId.isEmpty) return;
    if (!_deviceIdUnlocked) {
      final ok = await _authenticateBiometric(
        title: 'Unlock & Copy Device ID',
        reason: 'Use fingerprint, pattern, or PIN to reveal and copy Device ID',
      );
      if (!mounted || !ok) return;
      setState(() => _deviceIdUnlocked = true);
    }
    await Clipboard.setData(ClipboardData(text: _deviceId));
    _showSnack('Device ID copied');
  }

  Future<void> _checkPendingPairingDeepLink() async {
    if (!mounted || _isLoggedIn || _busy) return;
    try {
      final raw = await _nativeChannel.invokeMethod<dynamic>(
        'consumePendingPairingCode',
      );
      final code = raw?.toString().trim() ?? '';
      if (code.isNotEmpty && mounted && !_isLoggedIn) {
        await _openPairWithWebsiteDialog(initialCode: code);
      }
    } catch (_) {}
  }

  Future<void> _openPairWithWebsiteDialog({String initialCode = ''}) async {
    if (!mounted || _busy) return;
    if (!_disclosureAccepted) {
      final consented = await _ensureCapabilityDisclosure('device_id');
      if (!mounted || !consented) return;
    }

    final res = await showDialog<Map<String, dynamic>>(
      context: context,
      barrierDismissible: false,
      builder: (_) => _PairWithWebsiteDialog(
        nativeChannel: _nativeChannel,
        initialCode: initialCode,
        onSnack: _showSnack,
      ),
    );
    if (!mounted || res == null) return;
    final email = res['email']?.toString() ?? '';
    final devId = res['deviceId']?.toString() ?? '';
    final msg = res['message']?.toString() ?? '';
    if (email.isEmpty) return;

    final lockVerified = await _authenticateBiometric(
      title: 'Confirm Device Pairing',
      reason:
          'Verify fingerprint, pattern, or PIN to lock this device to $email',
    );
    if (!mounted) return;
    if (!lockVerified) {
      await _nativeChannel.invokeMethod<dynamic>('logoutSingleGoogleEmail');
      if (!mounted) return;
      const lockErr =
          'Phone lock verification is required to complete website pairing.';
      setState(() {
        _isLoggedIn = false;
        _boundEmail = '';
        _loginError = lockErr;
      });
      _showSnack(lockErr);
      return;
    }

    FocusManager.instance.primaryFocus?.unfocus();
    setState(() {
      if (devId.isNotEmpty) _deviceId = devId;
      _boundEmail = email;
      _isLoggedIn = true;
      _loginError = null;
      _deviceIdUnlocked = false;
      _navIndex = 0;
    });
    if (_isFullAdminFlavor) {
      try {
        await _nativeChannel.invokeMethod<dynamic>('pollDeviceCommands');
      } catch (_) {}
    }
    _showSnack(msg.isNotEmpty ? msg : 'Device paired with website.');
  }

  Future<void> _openForgotMailDialog() async {
    if (!mounted || _busy) return;
    if (!_disclosureAccepted) {
      final consented = await _ensureCapabilityDisclosure('device_id');
      if (!mounted || !consented) return;
    }
    final bioOk = await _authenticateBiometric(
      title: 'Recover Account',
      reason:
          'Verify fingerprint, pattern, or PIN to unlock Device ID and send recovery OTP',
    );
    if (!mounted) return;
    if (!bioOk) {
      _showSnack(
        'Phone biometric or PIN verification is required to recover your account.',
      );
      return;
    }

    final res = await showDialog<Map<String, dynamic>>(
      context: context,
      barrierDismissible: false,
      builder: (_) => _ForgotMailDialog(
        nativeChannel: _nativeChannel,
        initialDeviceId: _deviceId,
        onSnack: _showSnack,
      ),
    );
    if (!mounted || res == null) return;
    final email = res['email']?.toString() ?? '';
    final devId = res['deviceId']?.toString() ?? '';
    if (email.isNotEmpty) {
      FocusManager.instance.primaryFocus?.unfocus();
      setState(() {
        if (devId.isNotEmpty) _deviceId = devId;
        _boundEmail = email;
        _isLoggedIn = true;
        _loginError = null;
        _deviceIdUnlocked = false;
        _navIndex = 0;
      });
      if (_isFullAdminFlavor) {
        try {
          await _nativeChannel.invokeMethod<dynamic>('pollDeviceCommands');
        } catch (_) {}
      }
    }
  }

  Future<void> _loginSingleEmail() async {
    if (_busy) return;
    final input = _emailController.text.trim();
    if (input.isEmpty) {
      const msg = 'Enter a valid Google email address.';
      setState(() => _loginError = msg);
      _showSnack(msg);
      return;
    }
    if (!_disclosureAccepted) {
      final consented = await _ensureCapabilityDisclosure('device_id');
      if (!mounted || !consented) return;
    }
    setState(() {
      _busy = true;
      _loginError = null;
    });
    try {
      final startRaw = await _nativeChannel.invokeMethod<dynamic>(
        'startLoginEmailOtp',
        {'email': input},
      );
      final startRes = startRaw is Map ? startRaw : const <dynamic, dynamic>{};
      final sentOk = startRes['ok'] == true;
      final devId = startRes['deviceId']?.toString() ?? '';
      final sentMsg = startRes['message']?.toString() ?? '';
      if (!mounted) return;
      if (devId.isNotEmpty) {
        setState(() => _deviceId = devId);
      }
      if (!sentOk) {
        final err = sentMsg.isNotEmpty
            ? sentMsg
            : 'Unable to send Email OTP for this account.';
        setState(() {
          _isLoggedIn = false;
          _loginError = err;
        });
        _showSnack(err);
        return;
      }
      _showSnack(sentMsg.isNotEmpty ? sentMsg : '6-digit OTP sent to $input');
      setState(() => _busy = false);

      final res = await showDialog<Map<String, dynamic>>(
        context: context,
        barrierDismissible: false,
        builder: (_) => _LoginOtpDialog(
          nativeChannel: _nativeChannel,
          email: input,
          onSnack: _showSnack,
        ),
      );
      if (!mounted || res == null) return;
      final ok = res['ok'] == true;
      final email = res['email']?.toString() ?? '';
      final verifiedDevId = res['deviceId']?.toString() ?? '';
      final isFirstReg = res['isFirstRegistration'] == true;
      final msg = res['message']?.toString() ?? '';
      if (verifiedDevId.isNotEmpty) {
        setState(() => _deviceId = verifiedDevId);
      }
      if (ok && email.isNotEmpty) {
        // Require phone fingerprint/pattern/PIN/password to complete & lock registration
        final lockVerified = await _authenticateBiometric(
          title: isFirstReg ? 'Lock Device Registration' : 'Verify Phone Lock',
          reason: isFirstReg
              ? 'Authenticate with fingerprint, pattern, or PIN to lock your new device binding'
              : 'Authenticate with fingerprint, pattern, or PIN to sign in',
        );
        if (!mounted) return;
        if (!lockVerified) {
          await _nativeChannel.invokeMethod<dynamic>('logoutSingleGoogleEmail');
          if (!mounted) return;
          const lockErr =
              'Phone fingerprint, pattern, or PIN verification is required to complete registration.';
          setState(() {
            _isLoggedIn = false;
            _boundEmail = '';
            _loginError = lockErr;
          });
          _showSnack(lockErr);
          return;
        }
        FocusManager.instance.primaryFocus?.unfocus();
        setState(() {
          _boundEmail = email;
          _isLoggedIn = true;
          _loginError = null;
          _deviceIdUnlocked = false;
          _navIndex = 0;
        });
        if (_isFullAdminFlavor) {
          try {
            await _nativeChannel.invokeMethod<dynamic>('pollDeviceCommands');
          } catch (_) {}
        }
        _showSnack(msg.isNotEmpty ? msg : 'Logged in with verified Email OTP');
      } else {
        final err = msg.isNotEmpty
            ? msg
            : 'Login rejected by device_bindings policy.';
        setState(() {
          _isLoggedIn = false;
          _loginError = err;
        });
        _showSnack(err);
      }
    } catch (e) {
      final err = _formatChannelError(e, 'Login failed');
      if (mounted) {
        setState(() => _loginError = err);
      }
      _showSnack(err);
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _logoutEmail() async {
    if (_busy) return;
    final verified = await _authenticateBiometric(
      title: 'Confirm Sign Out',
      reason: 'Verify fingerprint, pattern, or PIN to sign out',
    );
    if (!mounted || !verified) return;

    setState(() => _busy = true);
    try {
      await _nativeChannel.invokeMethod<dynamic>('logoutSingleGoogleEmail');
      if (!mounted) return;
      FocusManager.instance.primaryFocus?.unfocus();
      setState(() {
        _boundEmail = '';
        _isLoggedIn = false;
        _credentialLocked = false;
        _deviceIdUnlocked = false;
        _loginError = null;
      });
      _showSnack('Signed out (Device ID remains locked)');
    } catch (e) {
      _showSnack(_formatChannelError(e, 'Logout failed'));
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _openPrivacyPolicyNotice() async {
    if (!mounted) return;
    await showDialog<void>(
      context: context,
      builder: (ctx) => AlertDialog(
        backgroundColor: const Color(0xFF0D1424),
        title: const Text(
          'Privacy Policy',
          style: TextStyle(fontSize: 16, fontWeight: FontWeight.w700),
        ),
        content: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            const Text(
              'Review our data collection, encryption, device-binding, and anti-theft recovery disclosures at:',
              style: TextStyle(fontSize: 12.5, color: Colors.white70),
            ),
            const SizedBox(height: 10),
            Container(
              width: double.infinity,
              padding: const EdgeInsets.all(10),
              decoration: BoxDecoration(
                color: const Color(0xFF080E1B),
                borderRadius: BorderRadius.circular(10),
                border: Border.all(color: const Color(0x3300E5FF)),
              ),
              child: const SelectableText(
                kPrivacyPolicyUrl,
                style: TextStyle(
                  fontSize: 11.5,
                  fontFamily: 'monospace',
                  color: Color(0xFF00E5FF),
                ),
              ),
            ),
          ],
        ),
        actions: [
          TextButton.icon(
            onPressed: () async {
              await Clipboard.setData(
                const ClipboardData(text: kPrivacyPolicyUrl),
              );
              if (ctx.mounted) {
                Navigator.of(ctx).pop();
              }
              _showSnack('Privacy Policy URL copied');
            },
            icon: const Icon(Icons.copy, size: 16),
            label: const Text('COPY URL'),
          ),
          FilledButton(
            onPressed: () => Navigator.of(ctx).pop(),
            child: const Text('CLOSE'),
          ),
        ],
      ),
    );
  }

  String? _consentGroupForPermKey(String permKey) {
    switch (permKey) {
      case 'accessibility':
        return 'accessibility';
      case 'overlay':
      case 'dnd':
        return 'overlay_dnd';
      case 'device_admin':
        return 'device_admin';
      case 'sms':
        return 'sms';
      case 'notification_listener':
        return 'notification_listener';
      case 'location':
      case 'background_location':
      case 'exact_alarm':
        return 'background_location';
      case 'camera':
        return 'camera';
      case 'phone':
        return 'phone';
      default:
        return null;
    }
  }

  Map<String, dynamic> _disclosureSpecForGroup(String group) {
    switch (group) {
      case 'device_id':
        return {
          'title': 'Device Identifier & Account Binding Disclosure',
          'bullets': const [
            '• Hardware Device ID (MediaDrm + ANDROID_ID): Recovery Sentinel reads Widevine MediaDrm (PROPERTY_DEVICE_UNIQUE_ID) combined with Settings.Secure.ANDROID_ID and hashes them with SHA-256 into an immutable Device ID (WD-...).',
            '• Purpose: Enforces strict 1-email-to-1-device ownership in Supabase (device_bindings) so unauthorized users cannot hijack or swap accounts on a stolen phone.',
            '• Privacy & Storage: Transmitted strictly over HTTPS TLS to your authenticated Supabase project and masked in the UI behind your phone lock.',
          ],
        };
      case 'accessibility':
        return {
          'title': 'Accessibility Service Disclosure',
          'bullets': const [
            '• API Used: Android AccessibilityService (StatusBarBlockAccessibilityService), scoped strictly to com.android.systemui with canRetrieveWindowContent = false.',
            '• Purpose: Assists lock-screen protection only when you explicitly arm Fake Shutdown / Anti-Theft Lock and activate the service.',
            '• Data Scope: Does NOT read screen text, passwords, keystrokes, or personal messages, and is disabled cleanly when Fake Shutdown is turned OFF.',
          ],
        };
      case 'overlay_dnd':
        return {
          'title': 'Fake Shutdown, Appear on Top & DND Disclosure',
          'bullets': const [
            '• 5-Minute Blackout Lockscreen: Launching Fake Shutdown displays a full-screen black lock screen (FakeShutdownActivity) over lock screen for up to 5 minutes.',
            '• Appear on Top & DND: Uses SYSTEM_ALERT_WINDOW and temporary Do Not Disturb (INTERRUPTION_FILTER_NONE) muting while active; normal notification state is restored on exit.',
            '• How to Exit: Triple-tap the top-left corner of the screen, send an authorized "FAKESHUTDOWN OFF" SMS, or toggle Fake Shutdown OFF in Features.',
          ],
        };
      case 'device_admin':
        return {
          'title': 'Device Admin Screen Lock Disclosure',
          'bullets': const [
            '• DevicePolicyManager.lockNow(): Allows Recovery Sentinel (SentinelDeviceAdminReceiver) to lock your screen immediately when Fake Shutdown is triggered or exited.',
            '• How to Deactivate Before Uninstalling: Turn Fake Shutdown OFF or go to Android Settings -> Security -> Device admin apps -> Recovery Sentinel Device Lock -> Deactivate before uninstalling the app.',
          ],
        };
      case 'sms':
        return {
          'title': 'SMS Commands & Background Alerts Disclosure',
          'bullets': const [
            '• Incoming SMS Inspection (RECEIVE_SMS): SmsCommandReceiver inspects incoming SMS messages solely to match commands from your explicitly configured Trusted Numbers: SEND YOUR BEAT, STOP THE BEAT, FAKESHUTDOWN ON/OFF, SEND THE PHOTOFRONT, and SIM STATUS.',
            '• Pre-Auth Privacy: Messages from unknown/unauthorized numbers are immediately ignored and never logged or stored.',
            '• Outgoing SMS (SEND_SMS): Automatically transmits background alerts for POWER_OFF_SMS, POWER_ON_SMS, SIM_CHANGE, beat coordinates, and photo links only to your trusted contacts.',
          ],
        };
      case 'notification_listener':
        return {
          'title': 'RCS Notification Listener Disclosure',
          'bullets': const [
            '• Scoped Apps Only: CommandNotificationListener only reads incoming notifications from Google Messages (com.google.android.apps.messaging) and Samsung Messages (com.samsung.android.messaging) to support RCS recovery commands.',
            '• Owner-Authorized Only: Notifications from senders not present in your Trusted Numbers list are ignored immediately without logging or storing notification content.',
          ],
        };
      case 'background_location':
        return _isFullAdminFlavor
            ? {
                'title': 'Location & Background Recovery Disclosure',
                'bullets': const [
                  '• Background Collection: Recovery Sentinel collects location data to track your device and share Google Maps recovery links even when the app is closed or not in use.',
                  '• Exact Triggers: Location is captured in the background only during SIM_CHANGE events, POWER_ON_SMS (boot), POWER_OFF_SMS (pre-shutdown), manual TEST, or active 30s beats started by an authorized "SEND YOUR BEAT" SMS.',
                  '• Stopping Beats: Send "STOP THE BEAT" or set 30s Location Sharing OFF at any time to halt continuous updates immediately.',
                ],
              }
            : {
                'title': 'Location Check-In Disclosure',
                'bullets': const [
                  '• Foreground Location Collection: Recovery Sentinel accesses GPS coordinates when you enable Location Check-In or trigger a manual check-in TEST.',
                  '• Cloud Sync Only: Uploads encrypted-in-transit coordinates and Maps links over HTTPS TLS solely to your bound account.',
                ],
              };
      case 'camera':
        return _isFullAdminFlavor
            ? {
                'title': 'Front Camera Background Capture Disclosure',
                'bullets': const [
                  '• Background Foreground Service: FrontPhotoForegroundService uses the front camera only when triggered by an authorized "SEND THE PHOTOFRONT" SMS or manual TEST, then closes the camera immediately.',
                  '• Upload & Alerts: Compresses and uploads the photo to Supabase Storage (device-captures), sends an email notification via /functions/v1/send-photo-alert, and sends a viewing link via SMS to trusted contacts.',
                  '• Opt-In Extreme Fallback: Only when "Extreme Offline Photo SMS" is explicitly enabled ON and offline >20s, a tiny Base64 thumbnail (max 10 SMS chunks) is sent.',
                ],
              }
            : {
                'title': 'Front Camera Capture Disclosure',
                'bullets': const [
                  '• Foreground Capture: FrontPhotoForegroundService accesses the front camera only when you trigger a manual capture TEST, then closes the camera immediately.',
                  '• Cloud Upload & Email Alert: Compresses and uploads the photo to Supabase Storage (device-captures), logs PHOTO_FRONT, and sends an email alert via /functions/v1/send-photo-alert.',
                ],
              };
      case 'phone':
      default:
        return _isFullAdminFlavor
            ? {
                'title': 'Phone & SIM Status Disclosure',
                'bullets': const [
                  '• SIM & Phone Metadata: Uses READ_PHONE_STATE and READ_PHONE_NUMBERS to detect active SIM slots, carrier operator names, and SIM line details.',
                  '• Background Triggers: Automatically logs and alerts your bound account and trusted contacts on SIM_CHANGE, POWER_ON_SMS, POWER_OFF_SMS, and authorized "SIM STATUS" requests.',
                ],
              }
            : {
                'title': 'Phone & SIM Status Disclosure',
                'bullets': const [
                  '• SIM & Carrier State: Uses READ_PHONE_STATE to check carrier operator name and active SIM slot status during foreground checks.',
                  '• Account Logging Only: Syncs status snapshots to your authenticated Supabase account without background SMS alerts.',
                ],
              };
    }
  }

  Future<bool> _ensureCapabilityDisclosure(
    String group, {
    bool forcePrompt = false,
  }) async {
    final alreadyAccepted = group == 'device_id'
        ? _disclosureAccepted
        : (_consentStates[group] == true);
    if (!forcePrompt && alreadyAccepted) return true;
    if (!mounted) return false;

    final spec = _disclosureSpecForGroup(group);
    final title = spec['title'] as String;
    final bullets = spec['bullets'] as List<String>;

    final agreed = await showDialog<bool>(
      context: context,
      barrierDismissible: false,
      builder: (ctx) => AlertDialog(
        backgroundColor: const Color(0xFF0D1424),
        title: Text(
          title,
          style: const TextStyle(fontSize: 15.5, fontWeight: FontWeight.w700),
        ),
        content: SingleChildScrollView(
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            mainAxisSize: MainAxisSize.min,
            children: [
              ...bullets.map(
                (line) => Padding(
                  padding: const EdgeInsets.only(bottom: 8),
                  child: Text(
                    line,
                    style: const TextStyle(
                      fontSize: 12,
                      color: Colors.white70,
                      height: 1.4,
                    ),
                  ),
                ),
              ),
              const SizedBox(height: 4),
              TextButton.icon(
                style: TextButton.styleFrom(padding: EdgeInsets.zero),
                onPressed: _openPrivacyPolicyNotice,
                icon: const Icon(
                  Icons.privacy_tip_outlined,
                  size: 16,
                  color: Color(0xFF00E5FF),
                ),
                label: const Text(
                  'View Privacy Policy',
                  style: TextStyle(fontSize: 12, color: Color(0xFF00E5FF)),
                ),
              ),
            ],
          ),
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.of(ctx).pop(false),
            child: const Text(
              'DECLINE',
              style: TextStyle(color: Colors.redAccent),
            ),
          ),
          ElevatedButton(
            onPressed: () => Navigator.of(ctx).pop(true),
            style: ElevatedButton.styleFrom(
              backgroundColor: const Color(0xFF00E5FF),
              foregroundColor: Colors.black,
            ),
            child: const Text('I AGREE & CONTINUE'),
          ),
        ],
      ),
    );

    if (agreed != true) {
      _showSnack('Consent declined. Action cancelled.');
      return false;
    }

    try {
      await _nativeChannel.invokeMethod<dynamic>(
        'setDisclosureAccepted',
        {'group': group, 'accepted': true},
      );
      String? newlyResolvedId;
      if (group == 'device_id' && _deviceId.isEmpty) {
        final rawId = await _nativeChannel.invokeMethod<dynamic>('getDeviceId');
        final trimmed = rawId?.toString().trim() ?? '';
        if (trimmed.isNotEmpty) newlyResolvedId = trimmed;
      }
      if (mounted) {
        setState(() {
          _consentStates[group] = true;
          if (group == 'device_id') {
            _disclosureAccepted = true;
            if (newlyResolvedId != null) _deviceId = newlyResolvedId;
          }
        });
      }
      return true;
    } catch (e) {
      _showSnack(_formatChannelError(e, 'Could not save disclosure consent'));
      return false;
    }
  }

  Future<void> _configureNotificationListener() async {
    if (_busy || !mounted) return;
    if (!_isFullAdminFlavor) {
      _showSnack('Notification Listener is available in the fullAdmin build.');
      return;
    }
    final consented = await _ensureCapabilityDisclosure(
      'notification_listener',
      forcePrompt: true,
    );
    if (!mounted || !consented) return;

    _inSystemFlow = true;
    try {
      final granted = await _nativeChannel.invokeMethod<bool>(
        'requestPermissionGroupAndWait',
        {'group': 'notification_listener'},
      );
      if (!mounted) return;
      _showSnack(
        granted == true
            ? 'Notification Listener enabled for authorized RCS commands.'
            : 'Notification Listener not enabled in Android Settings.',
      );
    } catch (e) {
      _showSnack(
        _formatChannelError(e, 'Could not open Notification Access settings'),
      );
    } finally {
      Future<void>.delayed(const Duration(milliseconds: 350), () {
        _inSystemFlow = false;
      });
    }
  }

  Future<bool> _ensureFeaturePermissionsSequentially({
    required String featureTitle,
    required List<Map<String, String>> requiredPerms,
  }) async {
    const fullAdminOnlyKeys = {
      'sms',
      'background_location',
      'overlay',
      'dnd',
      'device_admin',
      'accessibility',
      'notification_listener',
      'battery_optimization',
      'exact_alarm',
    };
    final effectivePerms = _isFullAdminFlavor
        ? requiredPerms
        : requiredPerms
            .where((p) => !fullAdminOnlyKeys.contains(p['key'] ?? ''))
            .toList();

    _inSystemFlow = true;
    try {
      final latestRaw = await _nativeChannel.invokeMethod<dynamic>(
        'getPermissionStates',
      );
      var latest = _toBoolMap(latestRaw);

      for (final perm in effectivePerms) {
        final key = perm['key'] ?? '';
        final label = perm['label'] ?? key;
        if (key.isEmpty || latest[key] == true) continue;

        final consentGroup = _consentGroupForPermKey(key);
        if (consentGroup != null) {
          final consented = await _ensureCapabilityDisclosure(consentGroup);
          if (!consented || !mounted) return false;
        }

        if (!mounted) return false;
        _showSnack('Allow $label for $featureTitle');

        final granted = await _nativeChannel.invokeMethod<bool>(
          'requestPermissionGroupAndWait',
          {'group': key},
        );
        if (!mounted) return false;

        final refreshedRaw = await _nativeChannel.invokeMethod<dynamic>(
          'getPermissionStates',
        );
        latest = _toBoolMap(refreshedRaw);

        if (granted != true && latest[key] != true) {
          _showSnack('$label denied. $featureTitle turned OFF.');
          return false;
        }
      }
      return true;
    } catch (e) {
      _showSnack(_formatChannelError(e, 'Permission check failed'));
      return false;
    } finally {
      Future<void>.delayed(const Duration(milliseconds: 350), () {
        _inSystemFlow = false;
      });
    }
  }

  Future<void> _toggleFakeShutdown(bool turnOn) async {
    if (_busy) return;
    setState(() => _busy = true);
    try {
      if (turnOn) {
        final ok = await _ensureFeaturePermissionsSequentially(
          featureTitle: 'Fake Shutdown',
          requiredPerms: const [
            {'key': 'accessibility', 'label': 'Accessibility Shade Blocker'},
            {'key': 'overlay', 'label': 'Appear on Top'},
            {'key': 'device_admin', 'label': 'Device Admin Screen Lock'},
            {'key': 'sms', 'label': 'Send & Receive SMS'},
            {'key': 'dnd', 'label': 'Do Not Disturb Access'},
            {'key': 'notifications', 'label': 'Notifications'},
            {
              'key': 'battery_optimization',
              'label': 'Battery Optimization Exemption',
            },
          ],
        );
        if (!ok) {
          if (mounted) setState(() => _fakeShutdownOn = false);
          return;
        }
        await _nativeChannel.invokeMethod<dynamic>('setFakeShutdownEnabled', {
          'enabled': true,
        });
        if (!mounted) return;
        setState(() => _fakeShutdownOn = true);
        _showSnack('Fake Shutdown ARMED (Ready for "FAKESHUTDOWN ON" SMS or TEST)');
      } else {
        await _nativeChannel.invokeMethod<dynamic>('setFakeShutdownEnabled', {
          'enabled': false,
        });
        if (!mounted) return;
        setState(() => _fakeShutdownOn = false);
        _showSnack('Fake Shutdown OFF');
      }
    } catch (e) {
      if (mounted && turnOn) setState(() => _fakeShutdownOn = false);
      _showSnack(_formatChannelError(e, 'Failed to toggle Fake Shutdown'));
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _toggleLocation30s(bool turnOn) async {
    if (_busy) return;
    setState(() => _busy = true);
    try {
      if (turnOn) {
        final ok = await _ensureFeaturePermissionsSequentially(
          featureTitle: '30s Location Sharing',
          requiredPerms: const [
            {'key': 'location', 'label': 'Location (GPS / Network)'},
            {'key': 'background_location', 'label': 'Background Location'},
            {'key': 'sms', 'label': 'Send & Receive SMS'},
            {'key': 'notifications', 'label': 'Notifications'},
            {'key': 'exact_alarm', 'label': 'Exact Alarms'},
            {
              'key': 'battery_optimization',
              'label': 'Battery Optimization Exemption',
            },
          ],
        );
        if (!ok) {
          if (mounted) setState(() => _location30sOn = false);
          return;
        }
        await _nativeChannel.invokeMethod<dynamic>(
          'setLocationSharing30sEnabled',
          {'enabled': true},
        );
        if (!mounted) return;
        setState(() => _location30sOn = true);
        _showSnack(
          '30s Location Sharing ARMED (Send "SEND YOUR BEAT" SMS to start)',
        );
      } else {
        await _nativeChannel.invokeMethod<dynamic>(
          'setLocationSharing30sEnabled',
          {'enabled': false},
        );
        if (!mounted) return;
        setState(() {
          _location30sOn = false;
          _heartbeatActive = false;
        });
        _showSnack('30s Location Sharing OFF');
      }
    } catch (e) {
      if (mounted && turnOn) setState(() => _location30sOn = false);
      _showSnack(
        _formatChannelError(e, 'Failed to toggle 30s Location Sharing'),
      );
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _togglePhoneStatus(bool turnOn) async {
    if (_busy) return;
    setState(() => _busy = true);
    try {
      if (turnOn) {
        final ok = await _ensureFeaturePermissionsSequentially(
          featureTitle: 'Phone Status',
          requiredPerms: const [
            {'key': 'phone', 'label': 'Phone & SIM State'},
            {'key': 'sms', 'label': 'Send & Receive SMS'},
            {
              'key': 'battery_optimization',
              'label': 'Battery Optimization Exemption',
            },
          ],
        );
        if (!ok) {
          if (mounted) setState(() => _phoneStatusOn = false);
          return;
        }
        await _nativeChannel.invokeMethod<dynamic>('setPhoneStatusEnabled', {
          'enabled': true,
        });
        if (!mounted) return;
        setState(() => _phoneStatusOn = true);
        _showSnack('Phone Status ON');
      } else {
        await _nativeChannel.invokeMethod<dynamic>('setPhoneStatusEnabled', {
          'enabled': false,
        });
        if (!mounted) return;
        setState(() => _phoneStatusOn = false);
        _showSnack('Phone Status OFF');
      }
    } catch (e) {
      if (mounted && turnOn) setState(() => _phoneStatusOn = false);
      _showSnack(_formatChannelError(e, 'Failed to toggle Phone Status'));
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _toggleFrontCamera(bool turnOn) async {
    if (_busy) return;
    setState(() => _busy = true);
    try {
      if (turnOn) {
        final ok = await _ensureFeaturePermissionsSequentially(
          featureTitle: 'Front Camera Capture',
          requiredPerms: const [
            {'key': 'camera', 'label': 'Camera'},
            {'key': 'sms', 'label': 'Send & Receive SMS'},
            {
              'key': 'battery_optimization',
              'label': 'Battery Optimization Exemption',
            },
          ],
        );
        if (!ok) {
          if (mounted) setState(() => _frontCameraOn = false);
          return;
        }
        await _nativeChannel.invokeMethod<dynamic>('setFrontCameraEnabled', {
          'enabled': true,
        });
        if (!mounted) return;
        setState(() => _frontCameraOn = true);
        _showSnack('Front Camera Capture ON ("SEND THE PHOTOFRONT")');
      } else {
        await _nativeChannel.invokeMethod<dynamic>('setFrontCameraEnabled', {
          'enabled': false,
        });
        if (!mounted) return;
        setState(() => _frontCameraOn = false);
        _showSnack('Front Camera Capture OFF');
      }
    } catch (e) {
      if (mounted && turnOn) setState(() => _frontCameraOn = false);
      _showSnack(
        _formatChannelError(e, 'Failed to toggle Front Camera Capture'),
      );
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _toggleExtremeOfflinePhotoSms(bool turnOn) async {
    if (_busy) return;
    setState(() => _busy = true);
    try {
      if (turnOn) {
        final ok = await _ensureFeaturePermissionsSequentially(
          featureTitle: 'Extreme Offline Photo SMS',
          requiredPerms: const [
            {'key': 'camera', 'label': 'Camera'},
            {'key': 'sms', 'label': 'Send & Receive SMS'},
            {
              'key': 'battery_optimization',
              'label': 'Battery Optimization Exemption',
            },
          ],
        );
        if (!ok) {
          if (mounted) setState(() => _extremeOfflinePhotoSmsOn = false);
          return;
        }
        await _nativeChannel.invokeMethod<dynamic>(
          'setExtremeOfflinePhotoSmsEnabled',
          {'enabled': true},
        );
        if (!mounted) return;
        setState(() => _extremeOfflinePhotoSmsOn = true);
        _showSnack('Extreme Offline Photo SMS ON (max 10 SMS chunks)');
      } else {
        await _nativeChannel.invokeMethod<dynamic>(
          'setExtremeOfflinePhotoSmsEnabled',
          {'enabled': false},
        );
        if (!mounted) return;
        setState(() => _extremeOfflinePhotoSmsOn = false);
        _showSnack('Extreme Offline Photo SMS OFF');
      }
    } catch (e) {
      if (mounted && turnOn) {
        setState(() => _extremeOfflinePhotoSmsOn = false);
      }
      _showSnack(
        _formatChannelError(e, 'Failed to toggle Extreme Offline Photo SMS'),
      );
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _runDirectFeatureTest({
    required String title,
    required String testKey,
    required String guideText,
  }) async {
    if (_busy || !mounted) return;
    setState(() => _busy = true);
    String resultText = '';
    try {
      final out = await _nativeChannel.invokeMethod<dynamic>('runFeatureTest', {
        'feature': testKey,
      });
      resultText = out?.toString() ?? 'Test executed';
    } catch (e) {
      resultText = _formatChannelError(e, 'Test failed');
    } finally {
      if (mounted) setState(() => _busy = false);
    }

    if (!mounted) return;
    _showSnack(resultText);

    await showDialog<void>(
      context: context,
      builder: (ctx) => AlertDialog(
        backgroundColor: const Color(0xFF0E1629),
        shape: RoundedRectangleBorder(
          borderRadius: BorderRadius.circular(18),
          side: const BorderSide(color: Color(0x4400E5FF)),
        ),
        title: Text(
          'Test Result - $title',
          style: const TextStyle(fontSize: 15, fontWeight: FontWeight.w800),
        ),
        content: SingleChildScrollView(
          child: Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Container(
                width: double.infinity,
                padding: const EdgeInsets.all(10),
                decoration: BoxDecoration(
                  color: const Color(0xFF070C17),
                  borderRadius: BorderRadius.circular(10),
                  border: Border.all(color: const Color(0x4400E676)),
                ),
                child: Text(
                  resultText,
                  style: const TextStyle(
                    fontSize: 12,
                    color: Color(0xFF00E676),
                    fontWeight: FontWeight.w600,
                  ),
                ),
              ),
              const SizedBox(height: 12),
              Text(
                guideText,
                style: const TextStyle(
                  fontSize: 12,
                  color: Colors.white70,
                  height: 1.45,
                ),
              ),
            ],
          ),
        ),
        actions: [
          FilledButton(
            onPressed: () {
              FocusManager.instance.primaryFocus?.unfocus();
              WidgetsBinding.instance.addPostFrameCallback((_) {
                if (ctx.mounted) Navigator.of(ctx).pop();
              });
            },
            child: const Text('OK'),
          ),
        ],
      ),
    );
  }

  Future<void> _addCustomNumber() async {
    if (_busy) return;
    final num = _customPhoneController.text.trim();
    if (num.isEmpty) {
      _showSnack('Enter a mobile number.');
      return;
    }
    setState(() => _busy = true);
    try {
      final list = await _nativeChannel.invokeMethod<dynamic>(
        'addCustomNumber',
        {'number': num},
      );
      if (!mounted) return;
      _customPhoneController.clear();
      setState(() {
        _customNumbers = _toStringList(list);
      });
    } catch (e) {
      _showSnack(_formatChannelError(e, 'Failed to add number'));
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _removeCustomNumber(String phoneNum) async {
    if (_busy) return;
    setState(() => _busy = true);
    try {
      final list = await _nativeChannel.invokeMethod<dynamic>(
        'removeCustomNumber',
        {'number': phoneNum},
      );
      if (!mounted) return;
      setState(() {
        _customNumbers = _toStringList(list);
      });
    } catch (e) {
      _showSnack(_formatChannelError(e, 'Failed to remove number'));
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _clearLogs() async {
    if (_busy) return;
    setState(() => _busy = true);
    try {
      await _nativeChannel.invokeMethod<dynamic>('clearPersistedLogs');
      if (!mounted) return;
      setState(() => _logs.clear());
    } catch (e) {
      _showSnack(_formatChannelError(e, 'Failed to clear logs'));
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    if (!_isLoggedIn) {
      return _buildLoginScreen();
    }
    if (_credentialLocked) {
      return _buildAppLockGateScreen();
    }

    return Scaffold(
      appBar: AppBar(
        backgroundColor: const Color(0xFF0A1020),
        elevation: 0,
        title: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            const Text(
              'RECOVERY SENTINEL',
              style: TextStyle(
                fontSize: 15,
                fontWeight: FontWeight.w800,
                letterSpacing: 1.0,
              ),
            ),
            Text(
              _boundEmail,
              style: const TextStyle(fontSize: 11, color: Color(0xFF00E5FF)),
            ),
          ],
        ),
        actions: [
          IconButton(
            tooltip: 'Logout',
            icon: const Icon(Icons.logout, size: 20),
            onPressed: _busy ? null : _logoutEmail,
          ),
        ],
      ),
      body: _navIndex == 0
          ? _buildHomeScreen()
          : _navIndex == 1
          ? _buildFeaturesScreen()
          : _buildLogsScreen(),
      bottomNavigationBar: NavigationBar(
        selectedIndex: _navIndex,
        backgroundColor: const Color(0xFF0A1020),
        indicatorColor: const Color(0x2600E5FF),
        onDestinationSelected: (idx) {
          setState(() => _navIndex = idx);
        },
        destinations: const [
          NavigationDestination(
            icon: Icon(Icons.home_outlined),
            selectedIcon: Icon(Icons.home, color: Color(0xFF00E5FF)),
            label: 'Home',
          ),
          NavigationDestination(
            icon: Icon(Icons.tune_outlined),
            selectedIcon: Icon(Icons.tune, color: Color(0xFF00E5FF)),
            label: 'Features',
          ),
          NavigationDestination(
            icon: Icon(Icons.article_outlined),
            selectedIcon: Icon(Icons.article, color: Color(0xFF00E5FF)),
            label: 'Logs',
          ),
        ],
      ),
    );
  }

  Widget _buildAppLockGateScreen() {
    return Scaffold(
      body: SafeArea(
        child: Center(
          child: Padding(
            padding: const EdgeInsets.all(24),
            child: Container(
              constraints: const BoxConstraints(maxWidth: 400),
              padding: const EdgeInsets.all(24),
              decoration: BoxDecoration(
                color: const Color(0xFF0D1424),
                borderRadius: BorderRadius.circular(20),
                border: Border.all(color: const Color(0x5500E5FF)),
              ),
              child: Column(
                mainAxisSize: MainAxisSize.min,
                children: [
                  const Icon(
                    Icons.lock_outline,
                    size: 48,
                    color: Color(0xFF00E5FF),
                  ),
                  const SizedBox(height: 14),
                  const Text(
                    'RECOVERY SENTINEL LOCKED',
                    textAlign: TextAlign.center,
                    style: TextStyle(
                      fontSize: 16,
                      fontWeight: FontWeight.w800,
                      letterSpacing: 1.0,
                    ),
                  ),
                  const SizedBox(height: 8),
                  Text(
                    _lockGateMessage ??
                        'Verify your Pattern, PIN, or Fingerprint to unlock access.',
                    textAlign: TextAlign.center,
                    style: TextStyle(
                      fontSize: 12.5,
                      color: _lockGateMessage != null
                          ? Colors.redAccent
                          : Colors.white70,
                    ),
                  ),
                  const SizedBox(height: 20),
                  SizedBox(
                    width: double.infinity,
                    height: 46,
                    child: FilledButton.icon(
                      onPressed: _unlockPromptInFlight ? null : _promptAppUnlock,
                      icon: const Icon(Icons.fingerprint),
                      label: Text(
                        _unlockPromptInFlight
                            ? 'VERIFYING...'
                            : 'UNLOCK WITH PATTERN / PIN / FINGERPRINT',
                        style: const TextStyle(
                          fontSize: 12,
                          fontWeight: FontWeight.w700,
                        ),
                      ),
                    ),
                  ),
                ],
              ),
            ),
          ),
        ),
      ),
    );
  }

  Widget _buildLoginScreen() {
    return Scaffold(
      body: Container(
        decoration: const BoxDecoration(
          gradient: LinearGradient(
            begin: Alignment.topCenter,
            end: Alignment.bottomCenter,
            colors: [Color(0xFF080E1C), Color(0xFF050810)],
          ),
        ),
        child: Center(
          child: SingleChildScrollView(
            padding: const EdgeInsets.all(22),
            child: Container(
              padding: const EdgeInsets.all(24),
              decoration: BoxDecoration(
                color: const Color(0xE60E1629),
                borderRadius: BorderRadius.circular(22),
                border: Border.all(color: const Color(0x3300E5FF)),
              ),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [
                  const Icon(
                    Icons.lock_person_rounded,
                    size: 46,
                    color: Color(0xFF00E5FF),
                  ),
                  const SizedBox(height: 14),
                  const Text(
                    'GOOGLE EMAIL LOGIN',
                    textAlign: TextAlign.center,
                    style: TextStyle(
                      fontSize: 17,
                      fontWeight: FontWeight.w800,
                      letterSpacing: 0.9,
                    ),
                  ),
                  const SizedBox(height: 6),
                  const Text(
                    'Single email per device - Duplicate email blocked',
                    textAlign: TextAlign.center,
                    style: TextStyle(fontSize: 12, color: Colors.white60),
                  ),
                  if (_deviceId.isNotEmpty) ...[
                    const SizedBox(height: 12),
                    Container(
                      padding: const EdgeInsets.symmetric(
                        horizontal: 12,
                        vertical: 8,
                      ),
                      decoration: BoxDecoration(
                        color: const Color(0xFF080E1B),
                        borderRadius: BorderRadius.circular(10),
                        border: Border.all(color: const Color(0x2600E5FF)),
                      ),
                      child: Row(
                        children: [
                          const Icon(
                            Icons.fingerprint,
                            size: 16,
                            color: Color(0xFF00E5FF),
                          ),
                          const SizedBox(width: 8),
                          Expanded(
                            child: Text(
                              'Device ID: ${_maskDeviceId(_deviceId)}',
                              style: const TextStyle(
                                fontSize: 11,
                                fontFamily: 'monospace',
                                color: Colors.white70,
                              ),
                            ),
                          ),
                        ],
                      ),
                    ),
                  ] else ...[
                    const SizedBox(height: 12),
                    Container(
                      padding: const EdgeInsets.symmetric(
                        horizontal: 12,
                        vertical: 8,
                      ),
                      decoration: BoxDecoration(
                        color: const Color(0xFF080E1B),
                        borderRadius: BorderRadius.circular(10),
                        border: Border.all(color: const Color(0x33FFAB40)),
                      ),
                      child: Row(
                        children: [
                          const Icon(
                            Icons.shield_outlined,
                            size: 16,
                            color: Color(0xFFFFAB40),
                          ),
                          const SizedBox(width: 8),
                          const Expanded(
                            child: Text(
                              'Hardware Device ID stays ungenerated until you accept privacy consent.',
                              style: TextStyle(
                                fontSize: 11,
                                color: Colors.white70,
                              ),
                            ),
                          ),
                          TextButton(
                            onPressed: _busy
                                ? null
                                : () => _ensureCapabilityDisclosure(
                                    'device_id',
                                  ),
                            child: const Text(
                              'CONSENT',
                              style: TextStyle(
                                fontSize: 11,
                                fontWeight: FontWeight.w700,
                              ),
                            ),
                          ),
                        ],
                      ),
                    ),
                  ],
                  if (_loginError != null) ...[
                    const SizedBox(height: 12),
                    Container(
                      padding: const EdgeInsets.all(10),
                      decoration: BoxDecoration(
                        color: const Color(0x2EFF5252),
                        borderRadius: BorderRadius.circular(10),
                        border: Border.all(color: const Color(0x77FF5252)),
                      ),
                      child: Text(
                        _loginError!,
                        style: const TextStyle(
                          fontSize: 11.5,
                          color: Color(0xFFFF8A80),
                        ),
                      ),
                    ),
                  ],
                  const SizedBox(height: 20),
                  TextField(
                    controller: _emailController,
                    keyboardType: TextInputType.emailAddress,
                    decoration: InputDecoration(
                      labelText: 'Google Email',
                      hintText: 'user@gmail.com',
                      prefixIcon: const Icon(Icons.mail_outline),
                      filled: true,
                      fillColor: const Color(0xFF090F1D),
                      border: OutlineInputBorder(
                        borderRadius: BorderRadius.circular(12),
                      ),
                    ),
                  ),
                  const SizedBox(height: 14),
                  SizedBox(
                    height: 46,
                    child: FilledButton(
                      onPressed: _busy ? null : _loginSingleEmail,
                      style: FilledButton.styleFrom(
                        shape: RoundedRectangleBorder(
                          borderRadius: BorderRadius.circular(12),
                        ),
                      ),
                      child: Text(
                        _busy ? 'CHECKING...' : 'CONTINUE',
                        style: const TextStyle(fontWeight: FontWeight.w700),
                      ),
                    ),
                  ),
                  const SizedBox(height: 8),
                  OutlinedButton.icon(
                    onPressed: _busy ? null : () => _openPairWithWebsiteDialog(),
                    icon: const Icon(
                      Icons.qr_code_2_rounded,
                      size: 18,
                      color: Color(0xFF00E5FF),
                    ),
                    label: const Text(
                      'Pair with Website / Link Existing Account',
                      style: TextStyle(
                        fontSize: 12.5,
                        fontWeight: FontWeight.w700,
                        color: Color(0xFF00E5FF),
                      ),
                    ),
                    style: OutlinedButton.styleFrom(
                      side: const BorderSide(color: Color(0x5500E5FF)),
                      padding: const EdgeInsets.symmetric(vertical: 11),
                      shape: RoundedRectangleBorder(
                        borderRadius: BorderRadius.circular(12),
                      ),
                    ),
                  ),
                  const SizedBox(height: 6),
                  Center(
                    child: TextButton.icon(
                      onPressed: _busy ? null : _openForgotMailDialog,
                      icon: const Icon(
                        Icons.fingerprint,
                        size: 18,
                        color: Color(0xFF00E676),
                      ),
                      label: const Text(
                        'Forgot Mail / Recover Account',
                        style: TextStyle(
                          fontSize: 13,
                          color: Color(0xFF00E676),
                          fontWeight: FontWeight.w700,
                        ),
                      ),
                    ),
                  ),
                  Center(
                    child: TextButton.icon(
                      onPressed: _openPrivacyPolicyNotice,
                      icon: const Icon(
                        Icons.privacy_tip_outlined,
                        size: 16,
                        color: Color(0xFF00E5FF),
                      ),
                      label: const Text(
                        'Privacy Policy',
                        style: TextStyle(
                          fontSize: 12,
                          color: Color(0xFF00E5FF),
                        ),
                      ),
                    ),
                  ),
                ],
              ),
            ),
          ),
        ),
      ),
    );
  }

  Widget _buildHomeScreen() {
    return ListView(
      padding: const EdgeInsets.all(16),
      children: [
        Container(
          padding: const EdgeInsets.all(16),
          decoration: BoxDecoration(
            color: const Color(0xFF0D1424),
            borderRadius: BorderRadius.circular(18),
            border: Border.all(color: const Color(0x3300E5FF)),
          ),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Row(
                mainAxisAlignment: MainAxisAlignment.spaceBetween,
                children: [
                  const Text(
                    'DEVICE & ACCOUNT BINDING',
                    style: TextStyle(
                      fontSize: 13,
                      fontWeight: FontWeight.w800,
                      letterSpacing: 0.7,
                      color: Color(0xFF00E5FF),
                    ),
                  ),
                  Container(
                    padding: const EdgeInsets.symmetric(
                      horizontal: 8,
                      vertical: 3,
                    ),
                    decoration: BoxDecoration(
                      color: const Color(0x1F00E676),
                      borderRadius: BorderRadius.circular(8),
                      border: Border.all(color: const Color(0x5500E676)),
                    ),
                    child: const Text(
                      'IMMUTABLE',
                      style: TextStyle(
                        fontSize: 9.5,
                        fontWeight: FontWeight.w800,
                        color: Color(0xFF00E676),
                      ),
                    ),
                  ),
                ],
              ),
              const SizedBox(height: 10),
              Text(
                'Bound Email: $_boundEmail',
                style: const TextStyle(fontSize: 12.5, color: Colors.white70),
              ),
              const SizedBox(height: 8),
              Container(
                padding: const EdgeInsets.symmetric(
                  horizontal: 12,
                  vertical: 8,
                ),
                decoration: BoxDecoration(
                  color: const Color(0xFF080E1B),
                  borderRadius: BorderRadius.circular(12),
                ),
                child: Row(
                  children: [
                    const Icon(
                      Icons.fingerprint,
                      size: 18,
                      color: Color(0xFF00E5FF),
                    ),
                    const SizedBox(width: 8),
                    Expanded(
                      child: _deviceIdUnlocked
                          ? SelectableText(
                              _deviceId.isEmpty ? 'Resolving...' : _deviceId,
                              style: const TextStyle(
                                fontSize: 12,
                                fontFamily: 'monospace',
                                fontWeight: FontWeight.w600,
                              ),
                            )
                          : Text(
                              _maskDeviceId(_deviceId),
                              style: const TextStyle(
                                fontSize: 12,
                                fontFamily: 'monospace',
                                fontWeight: FontWeight.w600,
                                color: Colors.white70,
                              ),
                            ),
                    ),
                    if (_deviceId.isNotEmpty)
                      TextButton.icon(
                        onPressed: _toggleRevealDeviceId,
                        icon: Icon(
                          _deviceIdUnlocked
                              ? Icons.visibility_off_outlined
                              : Icons.fingerprint,
                          size: 16,
                          color: const Color(0xFF00E5FF),
                        ),
                        label: Text(
                          _deviceIdUnlocked ? 'Hide' : 'Show / Copy',
                          style: const TextStyle(
                            fontSize: 11,
                            color: Color(0xFF00E5FF),
                            fontWeight: FontWeight.w700,
                          ),
                        ),
                      ),
                    if (_deviceId.isNotEmpty)
                      IconButton(
                        tooltip: 'Copy Device ID (Biometric Lock)',
                        icon: const Icon(
                          Icons.copy,
                          size: 16,
                          color: Colors.white60,
                        ),
                        onPressed: _copyDeviceIdWithBiometric,
                      ),
                  ],
                ),
              ),
            ],
          ),
        ),
        if (_isFullAdminFlavor) ...[
          const SizedBox(height: 14),
          Container(
            padding: const EdgeInsets.all(16),
            decoration: BoxDecoration(
              color: const Color(0xFF0D1424),
              borderRadius: BorderRadius.circular(18),
              border: Border.all(color: Colors.white10),
            ),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                const Text(
                  'CUSTOM NUMBERS',
                  style: TextStyle(
                    fontSize: 13,
                    fontWeight: FontWeight.w800,
                    letterSpacing: 0.7,
                    color: Color(0xFF00E676),
                  ),
                ),
                const SizedBox(height: 12),
                Row(
                  children: [
                    Expanded(
                      child: TextField(
                        controller: _customPhoneController,
                        keyboardType: TextInputType.phone,
                        decoration: InputDecoration(
                          hintText: '+919876543210',
                          filled: true,
                          fillColor: const Color(0xFF070C17),
                          border: OutlineInputBorder(
                            borderRadius: BorderRadius.circular(12),
                          ),
                          isDense: true,
                        ),
                      ),
                    ),
                    const SizedBox(width: 10),
                    SizedBox(
                      height: 44,
                      child: FilledButton(
                        onPressed: _busy ? null : _addCustomNumber,
                        style: FilledButton.styleFrom(
                          shape: RoundedRectangleBorder(
                            borderRadius: BorderRadius.circular(12),
                          ),
                        ),
                        child: const Text('ADD'),
                      ),
                    ),
                  ],
                ),
                const SizedBox(height: 12),
                if (_customNumbers.isEmpty)
                  Container(
                    width: double.infinity,
                    padding: const EdgeInsets.all(12),
                    decoration: BoxDecoration(
                      color: const Color(0xFF080E1B),
                      borderRadius: BorderRadius.circular(12),
                    ),
                    child: const Text(
                      'No trusted numbers added yet. Add a trusted phone number above.',
                      style: TextStyle(fontSize: 12, color: Colors.white60),
                    ),
                  ),
                ..._customNumbers.map(
                  (phoneNum) => Padding(
                    padding: const EdgeInsets.only(top: 8),
                    child: Container(
                      decoration: BoxDecoration(
                        color: const Color(0xFF080E1B),
                        borderRadius: BorderRadius.circular(12),
                      ),
                      child: ListTile(
                        dense: true,
                        leading: const Icon(
                          Icons.phone_android,
                          color: Color(0xFF00E676),
                          size: 20,
                        ),
                        title: Text(
                          phoneNum,
                          style: const TextStyle(fontWeight: FontWeight.w600),
                        ),
                        trailing: IconButton(
                          icon: const Icon(
                            Icons.close,
                            color: Colors.redAccent,
                            size: 18,
                          ),
                          onPressed: _busy
                              ? null
                              : () => _removeCustomNumber(phoneNum),
                        ),
                      ),
                    ),
                  ),
                ),
              ],
            ),
          ),
        ] else ...[
          const SizedBox(height: 14),
          Container(
            padding: const EdgeInsets.all(16),
            decoration: BoxDecoration(
              color: const Color(0xFF0D1424),
              borderRadius: BorderRadius.circular(18),
              border: Border.all(color: Colors.white10),
            ),
            child: const Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(
                  'PLAY-SAFE CLOUD MODE',
                  style: TextStyle(
                    fontSize: 13,
                    fontWeight: FontWeight.w800,
                    letterSpacing: 0.7,
                    color: Color(0xFF00E5FF),
                  ),
                ),
                SizedBox(height: 8),
                Text(
                  'Consent-based foreground telemetry and Supabase cloud sync are active without SMS, Accessibility, Overlay, or Device Admin permissions.',
                  style: TextStyle(fontSize: 12, color: Colors.white70),
                ),
              ],
            ),
          ),
        ],
      ],
    );
  }

  Widget _buildFeaturesScreen() {
    return ListView(
      padding: const EdgeInsets.all(16),
      children: [
        if (_isFullAdminFlavor) ...[
          _buildFeatureCard(
            title: 'Fake Shutdown',
            subtitle: 'FAKESHUTDOWN ON / OFF lock screen & Shade Blocker',
            isOn: _fakeShutdownOn,
            onActivate: () => _toggleFakeShutdown(true),
            onDeactivate: () => _toggleFakeShutdown(false),
            onTest: () => _runDirectFeatureTest(
              title: 'Fake Shutdown',
              testKey: 'fake_shutdown',
              guideText:
                  '- ON only arms Fake Shutdown and checks Accessibility, Overlay, Device Admin, SMS, DND, Notifications, and Battery Exemption.\n'
                  '- Authorized SMS "FAKESHUTDOWN ON" launches the blackout overlay ONLY when ARMED; press TEST to preview the overlay directly and triple-tap top-left corner or send "FAKESHUTDOWN OFF" to exit.',
            ),
          ),
          const SizedBox(height: 12),
        ],
        _buildFeatureCard(
          title: _isFullAdminFlavor
              ? '30s Location Sharing'
              : 'Location Check-In',
          subtitle: _isFullAdminFlavor
              ? 'SEND YOUR BEAT / STOP THE BEAT GPS + SMS telemetry'
              : 'Consent-based foreground GPS check-in & Supabase sync',
          isOn: _location30sOn,
          onActivate: () => _toggleLocation30s(true),
          onDeactivate: () => _toggleLocation30s(false),
          onTest: () => _runDirectFeatureTest(
            title: _isFullAdminFlavor
                ? '30s Location Sharing'
                : 'Location Check-In',
            testKey: 'location_30s',
            guideText: _isFullAdminFlavor
                ? '- ON arms Location, Background Location, SMS, Notifications, Exact Alarms, and Battery Exemption.\n'
                      '- Authorized SMS "SEND YOUR BEAT" starts 30s beats; "STOP THE BEAT" stops immediately.'
                : '- ON requests foreground Location and Notifications.\n'
                      '- Tap TEST to sync a single GPS check-in to your bound Supabase account.',
          ),
        ),
        const SizedBox(height: 12),
        _buildFeatureCard(
          title: 'Front Camera Capture',
          subtitle: _isFullAdminFlavor
              ? 'SEND THE PHOTOFRONT capture, Storage upload & SMS/Email link'
              : 'User-initiated front camera capture & Supabase upload',
          isOn: _frontCameraOn,
          onActivate: () => _toggleFrontCamera(true),
          onDeactivate: () => _toggleFrontCamera(false),
          onTest: () => _runDirectFeatureTest(
            title: 'Front Camera Capture',
            testKey: 'front_camera',
            guideText: _isFullAdminFlavor
                ? '- ON requests Camera, SMS, and Battery Exemption.\n'
                      '- Online: uploads JPEG to device-captures, logs PHOTO_FRONT, sends email + viewing-link SMS.\n'
                      '- Offline: replies via SMS immediately and queues upload via WorkManager.'
                : '- ON requests Camera access.\n'
                      '- Tap TEST to capture one photo, upload to device-captures, log PHOTO_FRONT, and send an email alert.',
          ),
        ),
        const SizedBox(height: 12),
        _buildFeatureCard(
          title: 'SIM & Phone Status',
          subtitle: _isFullAdminFlavor
              ? 'SIM STATUS, SIM_CHANGE, POWER_OFF_SMS & POWER_ON_SMS'
              : 'Foreground carrier & active SIM status check-in',
          isOn: _phoneStatusOn,
          onActivate: () => _togglePhoneStatus(true),
          onDeactivate: () => _togglePhoneStatus(false),
          onTest: () => _runDirectFeatureTest(
            title: 'SIM & Phone Status',
            testKey: 'phone_status',
            guideText: _isFullAdminFlavor
                ? '- ON requests Phone & SIM, SMS, and Battery Exemption.\n'
                      '- Automatically alerts on SIM_CHANGE / boot and replies to authorized "SIM STATUS" or "SEND SIM" SMS commands.'
                : '- ON requests Phone state access.\n'
                      '- Tap TEST to sync a foreground carrier and SIM slot snapshot to Supabase.',
          ),
        ),
        if (_isFullAdminFlavor) ...[
          const SizedBox(height: 12),
          _buildFeatureCard(
            title: 'Extreme Offline Photo SMS',
            subtitle: 'Opt-in fallback: max 10 Base64 SMS chunks when offline',
            isOn: _extremeOfflinePhotoSmsOn,
            onActivate: () => _toggleExtremeOfflinePhotoSms(true),
            onDeactivate: () => _toggleExtremeOfflinePhotoSms(false),
            onTest: () => _runDirectFeatureTest(
              title: 'Extreme Offline Photo SMS',
              testKey: 'extreme_offline_sms',
              guideText:
                  '- Default OFF to prevent SMS charges/carrier blocks.\n'
                  '- When ON and offline >20s after "SEND THE PHOTOFRONT", sends <=10 Base64 thumbnail SMS chunks (PF:1/N:...).',
            ),
          ),
        ],
        if (_isFullAdminFlavor) ...[
          const SizedBox(height: 12),
          Container(
            padding: const EdgeInsets.all(16),
            decoration: BoxDecoration(
              color: const Color(0xFF0D1424),
              borderRadius: BorderRadius.circular(18),
              border: Border.all(color: Colors.white10),
            ),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                const Text(
                  'RCS Notification Listener Setup',
                  style: TextStyle(fontSize: 14.5, fontWeight: FontWeight.w700),
                ),
                const SizedBox(height: 4),
                const Text(
                  'Optional RCS command fallback via CommandNotificationListener (Google & Samsung Messages only, trusted contacts only).',
                  style: TextStyle(fontSize: 12, color: Colors.white70),
                ),
                const SizedBox(height: 12),
                SizedBox(
                  width: double.infinity,
                  child: OutlinedButton.icon(
                    onPressed: _busy ? null : _configureNotificationListener,
                    icon: const Icon(
                      Icons.notifications_active_outlined,
                      size: 18,
                    ),
                    label: const Text('DISCLOSE & OPEN NOTIFICATION ACCESS'),
                  ),
                ),
              ],
            ),
          ),
        ],
      ],
    );
  }

  Widget _buildFeatureCard({
    required String title,
    required String subtitle,
    required bool isOn,
    required Future<void> Function() onActivate,
    required Future<void> Function() onDeactivate,
    required Future<void> Function() onTest,
  }) {
    return Container(
      padding: const EdgeInsets.all(16),
      decoration: BoxDecoration(
        color: const Color(0xFF0D1424),
        borderRadius: BorderRadius.circular(18),
        border: Border.all(
          color: isOn ? const Color(0x6600E676) : Colors.white10,
        ),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      title,
                      style: const TextStyle(
                        fontSize: 15,
                        fontWeight: FontWeight.w800,
                      ),
                    ),
                    const SizedBox(height: 4),
                    Text(
                      subtitle,
                      style: const TextStyle(
                        fontSize: 12,
                        color: Colors.white60,
                      ),
                    ),
                  ],
                ),
              ),
              const SizedBox(width: 8),
              Container(
                padding: const EdgeInsets.symmetric(
                  horizontal: 9,
                  vertical: 4,
                ),
                decoration: BoxDecoration(
                  color: isOn
                      ? const Color(0x1F00E676)
                      : const Color(0x14FFFFFF),
                  borderRadius: BorderRadius.circular(8),
                  border: Border.all(
                    color: isOn ? const Color(0x6600E676) : Colors.white24,
                  ),
                ),
                child: Text(
                  isOn ? 'ACTIVE' : 'INACTIVE',
                  style: TextStyle(
                    fontSize: 10,
                    fontWeight: FontWeight.w800,
                    letterSpacing: 0.6,
                    color: isOn ? const Color(0xFF00E676) : Colors.white60,
                  ),
                ),
              ),
            ],
          ),
          const SizedBox(height: 14),
          Row(
            children: [
              Expanded(
                child: FilledButton(
                  onPressed: _busy ? null : onActivate,
                  style: FilledButton.styleFrom(
                    backgroundColor: isOn
                        ? const Color(0xFF00C853)
                        : const Color(0xFF00E5FF),
                    foregroundColor: const Color(0xFF060911),
                    padding: const EdgeInsets.symmetric(vertical: 10),
                    shape: RoundedRectangleBorder(
                      borderRadius: BorderRadius.circular(10),
                    ),
                  ),
                  child: const Text(
                    'ON',
                    style: TextStyle(fontSize: 12, fontWeight: FontWeight.w800),
                  ),
                ),
              ),
              const SizedBox(width: 8),
              Expanded(
                child: OutlinedButton(
                  onPressed: _busy ? null : onDeactivate,
                  style: OutlinedButton.styleFrom(
                    foregroundColor: Colors.redAccent,
                    side: BorderSide(
                      color: isOn ? Colors.redAccent : Colors.white24,
                    ),
                    padding: const EdgeInsets.symmetric(vertical: 10),
                    shape: RoundedRectangleBorder(
                      borderRadius: BorderRadius.circular(10),
                    ),
                  ),
                  child: const Text(
                    'OFF',
                    style: TextStyle(fontSize: 12, fontWeight: FontWeight.w800),
                  ),
                ),
              ),
              const SizedBox(width: 8),
              Expanded(
                child: OutlinedButton.icon(
                  onPressed: _busy ? null : onTest,
                  icon: const Icon(
                    Icons.science_outlined,
                    size: 15,
                    color: Color(0xFF00E5FF),
                  ),
                  label: const Text(
                    'TEST',
                    style: TextStyle(
                      fontSize: 12,
                      fontWeight: FontWeight.w800,
                      color: Color(0xFF00E5FF),
                    ),
                  ),
                  style: OutlinedButton.styleFrom(
                    side: const BorderSide(color: Color(0x5500E5FF)),
                    padding: const EdgeInsets.symmetric(vertical: 10),
                    shape: RoundedRectangleBorder(
                      borderRadius: BorderRadius.circular(10),
                    ),
                  ),
                ),
              ),
            ],
          ),
        ],
      ),
    );
  }

  Widget _buildLogsScreen() {
    return Column(
      children: [
        Padding(
          padding: const EdgeInsets.fromLTRB(16, 12, 16, 8),
          child: Row(
            mainAxisAlignment: MainAxisAlignment.spaceBetween,
            children: [
              Text(
                'LOGS (${_logs.length})',
                style: const TextStyle(
                  fontSize: 13,
                  fontWeight: FontWeight.w800,
                  letterSpacing: 0.8,
                  color: Color(0xFF00E5FF),
                ),
              ),
              TextButton.icon(
                onPressed: _busy ? null : _clearLogs,
                icon: const Icon(Icons.delete_outline, size: 17),
                label: const Text('Clear'),
              ),
            ],
          ),
        ),
        Expanded(
          child: _logs.isEmpty
              ? const Center(
                  child: Text(
                    'No logs yet',
                    style: TextStyle(color: Colors.white54),
                  ),
                )
              : ListView.builder(
                  padding: const EdgeInsets.symmetric(horizontal: 16),
                  itemCount: _logs.length,
                  itemBuilder: (_, idx) => Container(
                    margin: const EdgeInsets.only(bottom: 8),
                    padding: const EdgeInsets.all(12),
                    decoration: BoxDecoration(
                      color: const Color(0xFF0D1424),
                      borderRadius: BorderRadius.circular(12),
                      border: Border.all(color: Colors.white10),
                    ),
                    child: Text(
                      _logs[idx],
                      style: const TextStyle(
                        fontSize: 11.5,
                        fontFamily: 'monospace',
                      ),
                    ),
                  ),
                ),
        ),
      ],
    );
  }
}

class _ForgotMailDialog extends StatefulWidget {
  final MethodChannel nativeChannel;
  final String initialDeviceId;
  final void Function(String msg) onSnack;

  const _ForgotMailDialog({
    required this.nativeChannel,
    required this.initialDeviceId,
    required this.onSnack,
  });

  @override
  State<_ForgotMailDialog> createState() => _ForgotMailDialogState();
}

class _ForgotMailDialogState extends State<_ForgotMailDialog> {
  final TextEditingController _otpCtrl = TextEditingController();
  final FocusNode _otpFocus = FocusNode();

  bool _busy = true;
  bool _otpSent = false;
  bool _closing = false;
  String _deviceId = '';
  String _maskedEmail = '';
  String? _errorText;

  @override
  void initState() {
    super.initState();
    _deviceId = widget.initialDeviceId;
    _startRecoveryAndSendOtp();
  }

  @override
  void dispose() {
    _otpFocus.dispose();
    _otpCtrl.dispose();
    super.dispose();
  }

  void _safePopDialog([Map<String, dynamic>? payload]) {
    if (_closing || !mounted) return;
    _closing = true;
    FocusManager.instance.primaryFocus?.unfocus();
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (mounted) {
        Navigator.of(context).pop(payload);
      }
    });
  }

  Future<void> _startRecoveryAndSendOtp() async {
    setState(() {
      _busy = true;
      _errorText = null;
    });
    try {
      final resRaw = await widget.nativeChannel.invokeMethod<dynamic>(
        'startBiometricAccountRecovery',
      );
      final res = resRaw is Map ? resRaw : const <dynamic, dynamic>{};
      final ok = res['ok'] == true;
      final devId = res['deviceId']?.toString() ?? '';
      final masked = res['maskedEmail']?.toString() ?? '';
      final msg =
          res['message']?.toString() ?? 'Unable to look up bound account.';
      if (!mounted) return;
      setState(() {
        if (devId.isNotEmpty) _deviceId = devId;
        if (masked.isNotEmpty) _maskedEmail = masked;
        _otpSent = ok;
        _errorText = ok ? null : msg;
      });
      if (ok) {
        widget.onSnack(msg);
      } else {
        widget.onSnack(msg);
      }
    } catch (e) {
      final msg = e is PlatformException
          ? (e.message ?? 'Account recovery failed')
          : 'Account recovery failed';
      if (!mounted) return;
      setState(() => _errorText = msg);
      widget.onSnack(msg);
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _verifyOtpAndLogin() async {
    final otp = _otpCtrl.text.trim();
    if (otp.length < 6) {
      const msg = 'Enter the 6-digit OTP sent to your masked email.';
      setState(() => _errorText = msg);
      widget.onSnack(msg);
      return;
    }
    setState(() {
      _busy = true;
      _errorText = null;
    });
    try {
      final resRaw = await widget.nativeChannel.invokeMethod<dynamic>(
        'verifyBiometricRecoveryOtp',
        {'otp': otp},
      );
      final res = resRaw is Map ? resRaw : const <dynamic, dynamic>{};
      final ok = res['ok'] == true;
      final email = res['email']?.toString() ?? '';
      final devId = res['deviceId']?.toString() ?? _deviceId;
      final msg =
          res['message']?.toString() ?? 'Invalid or expired OTP code.';
      if (!mounted || _closing) return;
      if (ok && email.isNotEmpty) {
        widget.onSnack(msg);
        _safePopDialog({'email': email, 'deviceId': devId});
      } else {
        setState(() => _errorText = msg);
        widget.onSnack(msg);
      }
    } catch (e) {
      final msg = e is PlatformException
          ? (e.message ?? 'OTP verification failed')
          : 'OTP verification failed';
      if (!mounted || _closing) return;
      setState(() => _errorText = msg);
      widget.onSnack(msg);
    } finally {
      if (mounted && !_closing) setState(() => _busy = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    return AlertDialog(
      backgroundColor: const Color(0xFF0E1629),
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(18),
        side: const BorderSide(color: Color(0x4400E676)),
      ),
      title: const Text(
        'Recover Account (Biometric + OTP)',
        style: TextStyle(fontSize: 15, fontWeight: FontWeight.w800),
      ),
      content: SingleChildScrollView(
        child: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            const Text(
              'Phone lock verified. Your immutable Device ID is unlocked below and an OTP is sent to your bound email.',
              style: TextStyle(fontSize: 12, color: Colors.white70),
            ),
            if (_deviceId.isNotEmpty) ...[
              const SizedBox(height: 12),
              Container(
                padding: const EdgeInsets.all(10),
                decoration: BoxDecoration(
                  color: const Color(0xFF070C17),
                  borderRadius: BorderRadius.circular(10),
                  border: Border.all(color: const Color(0x4400E5FF)),
                ),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    const Text(
                      'IMMUTABLE DEVICE ID (UNLOCKED)',
                      style: TextStyle(
                        fontSize: 10,
                        fontWeight: FontWeight.w800,
                        color: Color(0xFF00E5FF),
                      ),
                    ),
                    const SizedBox(height: 4),
                    Row(
                      children: [
                        Expanded(
                          child: SelectableText(
                            _deviceId,
                            style: const TextStyle(
                              fontSize: 12,
                              fontFamily: 'monospace',
                              fontWeight: FontWeight.w700,
                            ),
                          ),
                        ),
                        IconButton(
                          tooltip: 'Copy Device ID',
                          icon: const Icon(
                            Icons.copy,
                            size: 16,
                            color: Color(0xFF00E5FF),
                          ),
                          onPressed: () {
                            Clipboard.setData(ClipboardData(text: _deviceId));
                            widget.onSnack('Device ID copied');
                          },
                        ),
                      ],
                    ),
                  ],
                ),
              ),
            ],
            if (_busy && !_otpSent) ...[
              const SizedBox(height: 14),
              const Row(
                children: [
                  SizedBox(
                    width: 16,
                    height: 16,
                    child: CircularProgressIndicator(strokeWidth: 2),
                  ),
                  SizedBox(width: 10),
                  Expanded(
                    child: Text(
                      'Looking up bound account & sending 6-digit OTP...',
                      style: TextStyle(fontSize: 12, color: Colors.white70),
                    ),
                  ),
                ],
              ),
            ],
            if (_otpSent && _maskedEmail.isNotEmpty) ...[
              const SizedBox(height: 12),
              Container(
                padding: const EdgeInsets.all(10),
                decoration: BoxDecoration(
                  color: const Color(0x1400E676),
                  borderRadius: BorderRadius.circular(10),
                  border: Border.all(color: const Color(0x4400E676)),
                ),
                child: Row(
                  children: [
                    const Icon(
                      Icons.mark_email_read_outlined,
                      color: Color(0xFF00E676),
                      size: 18,
                    ),
                    const SizedBox(width: 8),
                    Expanded(
                      child: Text(
                        'OTP sent to $_maskedEmail',
                        style: const TextStyle(
                          fontSize: 12,
                          color: Colors.white,
                          fontWeight: FontWeight.w600,
                        ),
                      ),
                    ),
                  ],
                ),
              ),
              const SizedBox(height: 10),
              TextField(
                controller: _otpCtrl,
                focusNode: _otpFocus,
                enabled: !_busy && !_closing,
                keyboardType: TextInputType.number,
                maxLength: 6,
                decoration: InputDecoration(
                  labelText: '6-Digit OTP Code',
                  hintText: '123456',
                  counterText: '',
                  filled: true,
                  fillColor: const Color(0xFF070C17),
                  border: OutlineInputBorder(
                    borderRadius: BorderRadius.circular(10),
                  ),
                  isDense: true,
                ),
              ),
            ],
            if (_errorText != null) ...[
              const SizedBox(height: 10),
              Text(
                _errorText!,
                style: const TextStyle(fontSize: 11.5, color: Colors.redAccent),
              ),
            ],
          ],
        ),
      ),
      actions: [
        TextButton(
          onPressed: (_busy || _closing) ? null : () => _safePopDialog(),
          child: const Text('CANCEL'),
        ),
        if (!_busy && !_otpSent)
          FilledButton(
            onPressed: _startRecoveryAndSendOtp,
            child: const Text('RETRY'),
          ),
        if (_otpSent)
          FilledButton(
            onPressed: _busy ? null : _verifyOtpAndLogin,
            child: Text(_busy ? 'VERIFYING...' : 'VERIFY & LOGIN'),
          ),
      ],
    );
  }
}

class _LoginOtpDialog extends StatefulWidget {
  final MethodChannel nativeChannel;
  final String email;
  final void Function(String msg) onSnack;

  const _LoginOtpDialog({
    required this.nativeChannel,
    required this.email,
    required this.onSnack,
  });

  @override
  State<_LoginOtpDialog> createState() => _LoginOtpDialogState();
}

class _LoginOtpDialogState extends State<_LoginOtpDialog> {
  final TextEditingController _otpCtrl = TextEditingController();
  bool _busy = false;
  bool _closing = false;
  String? _errorText;

  @override
  void dispose() {
    _otpCtrl.dispose();
    super.dispose();
  }

  void _safePop([Map<String, dynamic>? payload]) {
    if (_closing || !mounted) return;
    _closing = true;
    FocusManager.instance.primaryFocus?.unfocus();
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (mounted) Navigator.of(context).pop(payload);
    });
  }

  Future<void> _resendOtp() async {
    if (_busy || _closing) return;
    setState(() {
      _busy = true;
      _errorText = null;
    });
    try {
      final raw = await widget.nativeChannel.invokeMethod<dynamic>(
        'startLoginEmailOtp',
        {'email': widget.email},
      );
      final res = raw is Map ? raw : const <dynamic, dynamic>{};
      final ok = res['ok'] == true;
      final msg = res['message']?.toString() ?? 'Failed to resend OTP.';
      if (!mounted || _closing) return;
      if (!ok) {
        setState(() => _errorText = msg);
      }
      widget.onSnack(msg);
    } catch (e) {
      final msg = e is PlatformException
          ? (e.message ?? 'Failed to resend OTP')
          : 'Failed to resend OTP';
      if (mounted && !_closing) setState(() => _errorText = msg);
      widget.onSnack(msg);
    } finally {
      if (mounted && !_closing) setState(() => _busy = false);
    }
  }

  Future<void> _verifyOtp() async {
    final otp = _otpCtrl.text.trim();
    if (otp.length < 6) {
      const msg = 'Enter the 6-digit OTP code from your email.';
      setState(() => _errorText = msg);
      widget.onSnack(msg);
      return;
    }
    setState(() {
      _busy = true;
      _errorText = null;
    });
    try {
      final raw = await widget.nativeChannel.invokeMethod<dynamic>(
        'verifyLoginEmailOtp',
        {'otp': otp},
      );
      final res = raw is Map ? raw : const <dynamic, dynamic>{};
      final ok = res['ok'] == true;
      final msg = res['message']?.toString() ?? 'Invalid or expired OTP code.';
      if (!mounted || _closing) return;
      if (ok) {
        _safePop({
          'ok': true,
          'email': res['email']?.toString() ?? widget.email,
          'deviceId': res['deviceId']?.toString() ?? '',
          'isFirstRegistration': res['isFirstRegistration'] == true,
          'message': msg,
        });
      } else {
        setState(() => _errorText = msg);
        widget.onSnack(msg);
      }
    } catch (e) {
      final msg = e is PlatformException
          ? (e.message ?? 'OTP verification failed')
          : 'OTP verification failed';
      if (!mounted || _closing) return;
      setState(() => _errorText = msg);
      widget.onSnack(msg);
    } finally {
      if (mounted && !_closing) setState(() => _busy = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    return AlertDialog(
      backgroundColor: const Color(0xFF0E1629),
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(18),
        side: const BorderSide(color: Color(0x4400E5FF)),
      ),
      title: const Text(
        'Verify Email OTP',
        style: TextStyle(fontSize: 15, fontWeight: FontWeight.w800),
      ),
      content: Column(
        mainAxisSize: MainAxisSize.min,
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Text(
            'Enter the 6-digit code sent to ${widget.email}. Verifying OTP enables authenticated web remote commands immediately.',
            style: const TextStyle(fontSize: 12, color: Colors.white70),
          ),
          const SizedBox(height: 12),
          TextField(
            controller: _otpCtrl,
            enabled: !_busy && !_closing,
            keyboardType: TextInputType.number,
            maxLength: 6,
            decoration: InputDecoration(
              labelText: '6-Digit OTP Code',
              hintText: '123456',
              counterText: '',
              filled: true,
              fillColor: const Color(0xFF070C17),
              border: OutlineInputBorder(
                borderRadius: BorderRadius.circular(10),
              ),
              isDense: true,
            ),
          ),
          if (_errorText != null) ...[
            const SizedBox(height: 10),
            Text(
              _errorText!,
              style: const TextStyle(fontSize: 11.5, color: Colors.redAccent),
            ),
          ],
        ],
      ),
      actions: [
        TextButton(
          onPressed: (_busy || _closing) ? null : () => _safePop(),
          child: const Text('CANCEL'),
        ),
        TextButton(
          onPressed: (_busy || _closing) ? null : _resendOtp,
          child: const Text('RESEND'),
        ),
        FilledButton(
          onPressed: (_busy || _closing) ? null : _verifyOtp,
          child: Text(_busy ? 'VERIFYING...' : 'VERIFY & CONTINUE'),
        ),
      ],
    );
  }
}

class _PairWithWebsiteDialog extends StatefulWidget {
  final MethodChannel nativeChannel;
  final String initialCode;
  final void Function(String msg) onSnack;

  const _PairWithWebsiteDialog({
    required this.nativeChannel,
    required this.initialCode,
    required this.onSnack,
  });

  @override
  State<_PairWithWebsiteDialog> createState() => _PairWithWebsiteDialogState();
}

class _PairWithWebsiteDialogState extends State<_PairWithWebsiteDialog> {
  final TextEditingController _codeCtrl = TextEditingController();
  final TextEditingController _emailCtrl = TextEditingController();
  final TextEditingController _otpCtrl = TextEditingController();
  final TextEditingController _phoneCtrl = TextEditingController();

  int _step = 0; // 0: code, 1: email confirm, 2: OTP + optional phone
  bool _busy = false;
  bool _closing = false;
  String _maskedEmail = '';
  List<String> _detectedSims = [];
  String? _errorText;

  @override
  void initState() {
    super.initState();
    _codeCtrl.text = widget.initialCode;
    _loadDetectedSims();
    if (widget.initialCode.trim().isNotEmpty) {
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (mounted) _previewCode();
      });
    }
  }

  @override
  void dispose() {
    _codeCtrl.dispose();
    _emailCtrl.dispose();
    _otpCtrl.dispose();
    _phoneCtrl.dispose();
    super.dispose();
  }

  Future<void> _loadDetectedSims() async {
    try {
      final raw = await widget.nativeChannel.invokeMethod<dynamic>(
        'getDetectedSimNumbers',
      );
      if (!mounted || raw is! List) return;
      final nums = raw
          .map((e) => e.toString().trim())
          .where((s) => s.isNotEmpty)
          .toList();
      setState(() {
        _detectedSims = nums;
        if (_phoneCtrl.text.trim().isEmpty && nums.isNotEmpty) {
          _phoneCtrl.text = nums.first;
        }
      });
    } catch (_) {}
  }

  void _safePop([Map<String, dynamic>? payload]) {
    if (_closing || !mounted) return;
    _closing = true;
    FocusManager.instance.primaryFocus?.unfocus();
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (mounted) Navigator.of(context).pop(payload);
    });
  }

  Future<void> _previewCode() async {
    final code = _codeCtrl.text.trim();
    if (code.isEmpty) {
      setState(() => _errorText = 'Enter the pairing code shown on the website.');
      return;
    }
    setState(() {
      _busy = true;
      _errorText = null;
    });
    try {
      final raw = await widget.nativeChannel.invokeMethod<dynamic>(
        'previewPairingSession',
        {'code': code},
      );
      final res = raw is Map ? raw : const <dynamic, dynamic>{};
      if (!mounted || _closing) return;
      if (res['ok'] == true) {
        setState(() {
          _maskedEmail = res['maskedEmail']?.toString() ?? '';
          _step = 1;
        });
      } else {
        setState(
          () => _errorText =
              res['message']?.toString() ?? 'Invalid or expired pairing code.',
        );
      }
    } catch (e) {
      if (mounted && !_closing) {
        setState(
          () => _errorText = e is PlatformException
              ? (e.message ?? 'Could not verify pairing code')
              : 'Could not verify pairing code',
        );
      }
    } finally {
      if (mounted && !_closing) setState(() => _busy = false);
    }
  }

  Future<void> _sendPairingOtp() async {
    final code = _codeCtrl.text.trim();
    final email = _emailCtrl.text.trim();
    if (email.isEmpty || !email.contains('@')) {
      setState(() => _errorText = 'Enter the full account email matching $_maskedEmail.');
      return;
    }
    setState(() {
      _busy = true;
      _errorText = null;
    });
    try {
      final raw = await widget.nativeChannel.invokeMethod<dynamic>(
        'startPairingEmailOtp',
        {'code': code, 'email': email},
      );
      final res = raw is Map ? raw : const <dynamic, dynamic>{};
      if (!mounted || _closing) return;
      if (res['ok'] == true) {
        widget.onSnack(res['message']?.toString() ?? 'OTP sent.');
        setState(() => _step = 2);
      } else {
        setState(
          () => _errorText =
              res['message']?.toString() ?? 'Email does not match pairing code.',
        );
      }
    } catch (e) {
      if (mounted && !_closing) {
        setState(
          () => _errorText = e is PlatformException
              ? (e.message ?? 'Failed to send pairing OTP')
              : 'Failed to send pairing OTP',
        );
      }
    } finally {
      if (mounted && !_closing) setState(() => _busy = false);
    }
  }

  Future<void> _confirmAndPair() async {
    final otp = _otpCtrl.text.trim();
    if (otp.length < 6) {
      setState(() => _errorText = 'Enter the 6-digit OTP code from your email.');
      return;
    }
    setState(() {
      _busy = true;
      _errorText = null;
    });
    try {
      final raw = await widget.nativeChannel.invokeMethod<dynamic>(
        'completeDevicePairing',
        {
          'otp': otp,
          'phoneNumber': _phoneCtrl.text.trim(),
        },
      );
      final res = raw is Map ? raw : const <dynamic, dynamic>{};
      if (!mounted || _closing) return;
      if (res['ok'] == true) {
        _safePop({
          'email': res['email']?.toString() ?? '',
          'deviceId': res['deviceId']?.toString() ?? '',
          'phoneNumber': res['phoneNumber']?.toString() ?? '',
          'phoneVerificationStatus':
              res['phoneVerificationStatus']?.toString() ?? 'UNVERIFIED',
          'message': res['message']?.toString() ?? 'Device paired.',
        });
      } else {
        setState(
          () => _errorText =
              res['message']?.toString() ?? 'Unable to complete device pairing.',
        );
      }
    } catch (e) {
      if (mounted && !_closing) {
        setState(
          () => _errorText = e is PlatformException
              ? (e.message ?? 'Device pairing failed')
              : 'Device pairing failed',
        );
      }
    } finally {
      if (mounted && !_closing) setState(() => _busy = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    return AlertDialog(
      backgroundColor: const Color(0xFF0E1629),
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(18),
        side: const BorderSide(color: Color(0x4400E5FF)),
      ),
      title: const Text(
        'Pair with Website',
        style: TextStyle(fontSize: 15.5, fontWeight: FontWeight.w800),
      ),
      content: SingleChildScrollView(
        child: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            if (_step == 0) ...[
              const Text(
                'Enter the short-lived pairing code shown in your Recovery Sentinel web dashboard (or scan its QR code with your camera).',
                style: TextStyle(fontSize: 12, color: Colors.white70),
              ),
              const SizedBox(height: 12),
              TextField(
                controller: _codeCtrl,
                enabled: !_busy && !_closing,
                textCapitalization: TextCapitalization.characters,
                decoration: InputDecoration(
                  labelText: 'Pairing Code',
                  hintText: 'RS-XXXX-XXXX-XXXX',
                  filled: true,
                  fillColor: const Color(0xFF070C17),
                  border: OutlineInputBorder(
                    borderRadius: BorderRadius.circular(10),
                  ),
                  isDense: true,
                ),
              ),
            ] else if (_step == 1) ...[
              Container(
                padding: const EdgeInsets.all(10),
                decoration: BoxDecoration(
                  color: const Color(0x1400E676),
                  borderRadius: BorderRadius.circular(10),
                  border: Border.all(color: const Color(0x4400E676)),
                ),
                child: Text(
                  'Valid pairing session for $_maskedEmail. Confirm the full email below to receive a 6-digit verification OTP.',
                  style: const TextStyle(fontSize: 12, color: Colors.white),
                ),
              ),
              const SizedBox(height: 12),
              TextField(
                controller: _emailCtrl,
                enabled: !_busy && !_closing,
                keyboardType: TextInputType.emailAddress,
                decoration: InputDecoration(
                  labelText: 'Confirm Account Email',
                  hintText: 'you@gmail.com',
                  filled: true,
                  fillColor: const Color(0xFF070C17),
                  border: OutlineInputBorder(
                    borderRadius: BorderRadius.circular(10),
                  ),
                  isDense: true,
                ),
              ),
            ] else ...[
              const Text(
                'Enter the 6-digit Email OTP to verify ownership and bind this device. Optionally confirm your phone number below (matched against active SIM when available).',
                style: TextStyle(fontSize: 12, color: Colors.white70),
              ),
              const SizedBox(height: 12),
              TextField(
                controller: _otpCtrl,
                enabled: !_busy && !_closing,
                keyboardType: TextInputType.number,
                maxLength: 6,
                decoration: InputDecoration(
                  labelText: '6-Digit Email OTP',
                  hintText: '123456',
                  counterText: '',
                  filled: true,
                  fillColor: const Color(0xFF070C17),
                  border: OutlineInputBorder(
                    borderRadius: BorderRadius.circular(10),
                  ),
                  isDense: true,
                ),
              ),
              const SizedBox(height: 10),
              TextField(
                controller: _phoneCtrl,
                enabled: !_busy && !_closing,
                keyboardType: TextInputType.phone,
                decoration: InputDecoration(
                  labelText: 'Device Phone Number (optional)',
                  hintText: '+919876543210',
                  helperText: _detectedSims.isNotEmpty
                      ? 'Active SIM detected — matching number marks SIM_MATCHED.'
                      : 'Manual entry is marked unverified until carrier SMS OTP is enabled.',
                  helperMaxLines: 2,
                  filled: true,
                  fillColor: const Color(0xFF070C17),
                  border: OutlineInputBorder(
                    borderRadius: BorderRadius.circular(10),
                  ),
                  isDense: true,
                ),
              ),
            ],
            if (_errorText != null) ...[
              const SizedBox(height: 10),
              Text(
                _errorText!,
                style: const TextStyle(fontSize: 11.5, color: Colors.redAccent),
              ),
            ],
          ],
        ),
      ),
      actions: [
        TextButton(
          onPressed: (_busy || _closing) ? null : () => _safePop(),
          child: const Text('CANCEL'),
        ),
        if (_step == 0)
          FilledButton(
            onPressed: _busy ? null : _previewCode,
            child: Text(_busy ? 'CHECKING...' : 'VERIFY CODE'),
          )
        else if (_step == 1)
          FilledButton(
            onPressed: _busy ? null : _sendPairingOtp,
            child: Text(_busy ? 'SENDING...' : 'SEND 6-DIGIT OTP'),
          )
        else
          FilledButton(
            onPressed: _busy ? null : _confirmAndPair,
            child: Text(_busy ? 'PAIRING...' : 'CONFIRM & PAIR'),
          ),
      ],
    );
  }
}
