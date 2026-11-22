import 'dart:async';
import 'dart:io';

import 'package:flet/flet.dart';
import 'package:flutter/foundation.dart';
import 'package:flutter/material.dart';
import 'package:flutter_web_plugins/url_strategy.dart';
import 'package:path/path.dart' as path;
import 'package:path_provider/path_provider.dart' as path_provider;

import 'flet_generated.dart';
import 'native_runtime_stub.dart'
    if (dart.library.ffi) 'native_runtime.dart' as nrt;

const bool isRelease = bool.fromEnvironment('dart.vm.product');

final ValueNotifier<BootStatus> _bootStatus =
    ValueNotifier<BootStatus>(const BootStatus(BootStage.startingUp));

String outLogFilename = "";

// global vars
List<String> _args = [];
String pageUrl = "";
String assetsDir = "";
String appDir = "";
Map<String, String> environmentVariables = Map.from(Platform.environment);

void main(List<String> args) async {
  if (kIsWeb && getFletRouteUrlStrategy() == "path") {
    usePathUrlStrategy();
  }

  FletDeepLinkingBootstrap.install();

  _args = List<String>.from(args);

  var devPageUrl = const String.fromEnvironment("FLET_PAGE_URL");
  if (devPageUrl != "") {
    _args.addAll([devPageUrl, "--debug"]);
  }

  for (var ext in extensions) {
    ext.ensureInitialized();
  }

  if (const bool.fromEnvironment("FLET_TEST")) {
    runApp(FutureBuilder(
      future: prepareApp(),
      builder: (context, snapshot) {
        if (snapshot.connectionState != ConnectionState.done) {
          return const SizedBox.shrink();
        }
        if (kIsWeb || (isDesktopPlatform() && _args.isNotEmpty)) {
          return FletApp(
            pageUrl: pageUrl,
            assetsDir: assetsDir,
            bootScreenName: bootScreenName,
            bootScreenOptions: bootScreenOptions,
            bootStatus: _bootStatus,
            extensions: extensions,
          );
        }
        return _ProdApp(args: args);
      },
    ));
    return;
  }

  runApp(BootHost(args: args));
}

class BootHost extends StatefulWidget {
  final List<String> args;

  const BootHost({super.key, required this.args});

  @override
  State<BootHost> createState() => _BootHostState();
}

class _BootHostState extends State<BootHost> {
  bool _prepared = false;

  @override
  void initState() {
    super.initState();
    _boot();
  }

  Future<void> _boot() async {
    Timer? preparingTimer;
    if (!kIsWeb && defaultTargetPlatform == TargetPlatform.android) {
      preparingTimer = Timer(const Duration(milliseconds: 400), () {
        _bootStatus.value = const BootStatus(BootStage.preparing);
      });
    }
    try {
      await prepareApp();
    } catch (e, stack) {
      preparingTimer?.cancel();
      _bootStatus.value =
          BootStatus(BootStage.preparing, error: "$e\n$stack");
      return;
    }
    preparingTimer?.cancel();
    _bootStatus.value = const BootStatus(BootStage.startingUp);
    if (!mounted) return;
    setState(() => _prepared = true);
  }

  @override
  Widget build(BuildContext context) {
    return Directionality(
      textDirection: TextDirection.ltr,
      child: Stack(
        children: [
          _prepared ? _buildApp() : const SizedBox.shrink(),
          _BootOverlay(status: _bootStatus),
        ],
      ),
    );
  }

  Widget _buildApp() {
    if (kIsWeb || (isDesktopPlatform() && _args.isNotEmpty)) {
      return FletApp(
        pageUrl: pageUrl,
        assetsDir: assetsDir,
        bootScreenName: bootScreenName,
        bootScreenOptions: bootScreenOptions,
        bootStatus: _bootStatus,
        extensions: extensions,
      );
    }
    return _ProdApp(args: widget.args);
  }
}

class _ProdApp extends StatefulWidget {
  final List<String> args;

  const _ProdApp({required this.args});

  @override
  State<_ProdApp> createState() => _ProdAppState();
}

class _ProdAppState extends State<_ProdApp> {
  @override
  void initState() {
    super.initState();
    runPythonApp(widget.args).then((result) {
      if (!mounted) return;
      _bootStatus.value = BootStatus(BootStage.startingUp,
          error: result ?? "The app exited unexpectedly.");
    }).catchError((Object e, StackTrace stack) {
      if (!mounted) return;
      _bootStatus.value =
          BootStatus(BootStage.startingUp, error: "$e\n$stack");
    });
  }

  @override
  Widget build(BuildContext context) {
    return FletApp(
      pageUrl: pageUrl,
      assetsDir: assetsDir,
      bootScreenName: bootScreenName,
      bootScreenOptions: bootScreenOptions,
      bootStatus: _bootStatus,
      channelBuilder: nrt.channelBuilder,
      dataChannelFactory: nrt.dataChannelFactory,
      extensions: extensions,
    );
  }
}

class _IrisLogoPainter extends CustomPainter {
  @override
  void paint(Canvas canvas, Size size) {
    final cx = size.width / 2;
    final cy = size.height / 2;

    final eyeWidth = size.width * 0.66;
    final eyeHeight = size.height * 0.40;
    final eyePath = Path()
      ..moveTo(cx - eyeWidth / 2, cy)
      ..quadraticBezierTo(cx, cy - eyeHeight, cx + eyeWidth / 2, cy)
      ..quadraticBezierTo(cx, cy + eyeHeight, cx - eyeWidth / 2, cy)
      ..close();

    final scleraPaint = Paint()
      ..color = Colors.white
      ..style = PaintingStyle.fill
      ..isAntiAlias = true;
    canvas.drawPath(eyePath, scleraPaint);

    final irisRadius = eyeHeight * 0.48;
    final irisLightPaint = Paint()
      ..color = const Color(0xFF60A5FA)
      ..style = PaintingStyle.fill
      ..isAntiAlias = true;
    canvas.drawCircle(Offset(cx, cy), irisRadius, irisLightPaint);

    final irisPrimaryPaint = Paint()
      ..color = const Color(0xFF1D5CD4)
      ..style = PaintingStyle.fill
      ..isAntiAlias = true;
    canvas.drawArc(
      Rect.fromCircle(center: Offset(cx, cy), radius: irisRadius),
      -1.5708,
      3.1416,
      true,
      irisPrimaryPaint,
    );

    final pupilRadius = irisRadius * 0.56;
    final pupilPaint = Paint()
      ..color = const Color(0xFF0B132B)
      ..style = PaintingStyle.fill
      ..isAntiAlias = true;
    canvas.drawCircle(Offset(cx, cy), pupilRadius, pupilPaint);

    final highlightPaint = Paint()
      ..color = Colors.white
      ..style = PaintingStyle.fill
      ..isAntiAlias = true;
    canvas.drawCircle(
      Offset(cx + pupilRadius * 0.35, cy - pupilRadius * 0.35),
      pupilRadius * 0.28,
      highlightPaint,
    );

    final strokePaint = Paint()
      ..color = const Color(0xFF0B132B)
      ..style = PaintingStyle.stroke
      ..strokeWidth = size.width * 0.045
      ..strokeCap = StrokeCap.round
      ..strokeJoin = StrokeJoin.round
      ..isAntiAlias = true;
    canvas.drawPath(eyePath, strokePaint);
  }

  @override
  bool shouldRepaint(covariant CustomPainter oldDelegate) => false;
}

class _BootOverlay extends StatefulWidget {
  final ValueNotifier<BootStatus> status;

  const _BootOverlay({required this.status});

  @override
  State<_BootOverlay> createState() => _BootOverlayState();
}

class _BootOverlayState extends State<_BootOverlay> {
  bool _fadingOut = false;
  bool _removed = false;

  @override
  void initState() {
    super.initState();
    widget.status.addListener(_onStatus);
    _onStatus();
  }

  void _onStatus() {
    if (_fadingOut || !widget.status.value.done) return;
    final fadeMs = parseInt(bootScreenOptions["fade_out_duration"], 0)!;
    setState(() {
      _fadingOut = true;
      if (fadeMs == 0) _removed = true;
    });
  }

  @override
  void dispose() {
    widget.status.removeListener(_onStatus);
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    if (_removed) return const SizedBox.shrink();
    final fadeMs = parseInt(bootScreenOptions["fade_out_duration"], 0)!;
    return IgnorePointer(
      ignoring: _fadingOut,
      child: AnimatedOpacity(
        opacity: _fadingOut ? 0.0 : 1.0,
        duration: Duration(milliseconds: fadeMs),
        onEnd: () {
          if (_fadingOut && !_removed) setState(() => _removed = true);
        },
        child: MaterialApp(
          debugShowCheckedModeBanner: false,
          builder: (context, _) => ValueListenableBuilder<BootStatus>(
            valueListenable: widget.status,
            builder: (context, state, _) {
              final isError = state.error != null && state.error!.isNotEmpty;
              return Scaffold(
                backgroundColor: const Color(0xFFF5F7FA),
                body: SafeArea(
                  child: isError
                      ? Padding(
                          padding: const EdgeInsets.all(24),
                          child: Center(
                            child: SingleChildScrollView(
                              child: Column(
                                mainAxisSize: MainAxisSize.min,
                                children: [
                                  const Icon(Icons.error_outline,
                                      color: Colors.red, size: 42),
                                  const SizedBox(height: 12),
                                  SelectableText(
                                    state.error!,
                                    style: const TextStyle(
                                      color: Color(0xFF0F1923),
                                      fontSize: 12,
                                    ),
                                  ),
                                ],
                              ),
                            ),
                          ),
                        )
                      : SizedBox(
                          width: double.infinity,
                          height: double.infinity,
                          child: Column(
                            mainAxisAlignment: MainAxisAlignment.spaceBetween,
                            crossAxisAlignment: CrossAxisAlignment.center,
                            children: [
                              const Padding(
                                padding: EdgeInsets.only(top: 44),
                                child: Text(
                                  "MAIS CLAREZA, MAIS AUTONOMIA",
                                  textAlign: TextAlign.center,
                                  style: TextStyle(
                                    color: Color(0xFF475569),
                                    fontSize: 11.5,
                                    fontWeight: FontWeight.w700,
                                    letterSpacing: 0.9,
                                  ),
                                ),
                              ),
                              Padding(
                                padding:
                                    const EdgeInsets.symmetric(horizontal: 32),
                                child: Column(
                                  mainAxisSize: MainAxisSize.min,
                                  children: [
                                    Container(
                                      width: 148,
                                      height: 148,
                                      decoration: BoxDecoration(
                                        shape: BoxShape.circle,
                                        color: const Color(0xFFF0F4F9),
                                        border: Border.all(
                                          color: const Color(0xFFE2E8F0),
                                          width: 1.4,
                                        ),
                                      ),
                                      alignment: Alignment.center,
                                      child: Container(
                                        width: 88,
                                        height: 88,
                                        decoration: BoxDecoration(
                                          color: const Color(0xFFE8F0FE),
                                          borderRadius:
                                              BorderRadius.circular(24),
                                        ),
                                        child: CustomPaint(
                                          painter: _IrisLogoPainter(),
                                        ),
                                      ),
                                    ),
                                    const SizedBox(height: 26),
                                    const Text(
                                      "IRIS",
                                      textAlign: TextAlign.center,
                                      style: TextStyle(
                                        color: Color(0xFF0F1923),
                                        fontSize: 34,
                                        fontWeight: FontWeight.w600,
                                        letterSpacing: 0.5,
                                      ),
                                    ),
                                    const SizedBox(height: 10),
                                    const Text(
                                      "Intelligent Recognition &\nIdentification System",
                                      textAlign: TextAlign.center,
                                      style: TextStyle(
                                        color: Color(0xFF64748B),
                                        fontSize: 15,
                                        fontWeight: FontWeight.w400,
                                        height: 1.38,
                                      ),
                                    ),
                                    const SizedBox(height: 22),
                                    const Text(
                                      "Um novo jeito de\nreconhecer as cores.",
                                      textAlign: TextAlign.center,
                                      style: TextStyle(
                                        color: Color(0xFF1E293B),
                                        fontSize: 12.5,
                                        fontWeight: FontWeight.w700,
                                        height: 1.35,
                                      ),
                                    ),
                                  ],
                                ),
                              ),
                              Padding(
                                padding: const EdgeInsets.only(bottom: 42),
                                child: Column(
                                  mainAxisSize: MainAxisSize.min,
                                  children: [
                                    ClipRRect(
                                      borderRadius: BorderRadius.circular(4),
                                      child: const SizedBox(
                                        width: 132,
                                        height: 3.5,
                                        child: LinearProgressIndicator(
                                          backgroundColor: Color(0xFFE2E8F0),
                                          valueColor:
                                              AlwaysStoppedAnimation<Color>(
                                            Color(0xFF1D5CD4),
                                          ),
                                        ),
                                      ),
                                    ),
                                    const SizedBox(height: 12),
                                    const Text(
                                      "Preparando o IRIS...",
                                      textAlign: TextAlign.center,
                                      style: TextStyle(
                                        color: Color(0xFF64748B),
                                        fontSize: 11.5,
                                        fontWeight: FontWeight.w500,
                                      ),
                                    ),
                                  ],
                                ),
                              ),
                            ],
                          ),
                        ),
                ),
              );
            },
          ),
        ),
      ),
    );
  }
}

Future prepareApp() async {
  if (!_args.contains("--debug") && isRelease) {
    // ignore: avoid_returning_null_for_void
    debugPrint = (String? message, {int? wrapWidth}) => null;
  } else {
    _args.remove("--debug");
  }

  await setupDesktop(
    hideWindowOnStart: hideWindowOnStart,
    waitUntilReadyToShow: !(const bool.fromEnvironment("FLET_TEST") &&
        defaultTargetPlatform == TargetPlatform.linux),
  );

  if (kIsWeb) {
    pageUrl = Uri.base.toString();
    assetsDir = getAssetsDir();
  } else if (_args.isNotEmpty && isDesktopPlatform()) {
    debugPrint("Flet app is running in Developer mode");
    pageUrl = _args[0];
    if (_args.length > 1) {
      var pidFilePath = _args[1];
      debugPrint("Args contain a path to PID file: $pidFilePath}");
      var pidFile = await File(pidFilePath).create();
      await pidFile.writeAsString("$pid");
    }
    if (_args.length > 2) {
      assetsDir = _args[2];
      debugPrint("Args contain a path assets directory: $assetsDir}");
    }
  } else {
    appDir = await nrt.getAppDir();

    assetsDir = path.join(appDir, "assets");

    WidgetsFlutterBinding.ensureInitialized();

    var appDataPath = path.join(
        (await path_provider.getApplicationSupportDirectory()).path, "data");
    if (!await Directory(appDataPath).exists()) {
      await Directory(appDataPath).create(recursive: true);
    }
    Directory.current = appDataPath;

    var appCachePath = (await path_provider.getApplicationCacheDirectory()).path;
    var appTempPath = (await path_provider.getTemporaryDirectory()).path;

    environmentVariables.putIfAbsent("FLET_APP_STORAGE_DATA", () => appDataPath);
    environmentVariables.putIfAbsent(
        "FLET_APP_STORAGE_CACHE", () => appCachePath);
    environmentVariables.putIfAbsent("FLET_APP_STORAGE_TEMP", () => appTempPath);

    outLogFilename = path.join(appCachePath, "console.log");
    environmentVariables.putIfAbsent("FLET_APP_CONSOLE", () => outLogFilename);

    environmentVariables.putIfAbsent(
        "FLET_PLATFORM", () => defaultTargetPlatform.name.toLowerCase());

    pageUrl = nrt.initBridges(environmentVariables);
  }

  if (!kIsWeb && assetsDir.isNotEmpty) {
    environmentVariables.putIfAbsent("FLET_ASSETS_DIR", () => assetsDir);
  }

  return "";
}

Future<String?> runPythonApp(List<String> args) async {
  if (nrt.pythonAlreadyRunning) {
    debugPrint(
        "Python already initialized (process reuse) — skipping SeriousPython.runProgram");
    return Completer<String>().future;
  }
  return nrt.runPython(
    moduleName: pythonModuleName,
    appDir: appDir,
    outLogFilename: outLogFilename,
    environmentVariables: environmentVariables,
    args: args,
  );
}
