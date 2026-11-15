import 'dart:async';
import 'dart:io';

import 'package:flet/flet.dart';
import 'package:flutter/foundation.dart';
import 'package:flutter/material.dart';
import 'package:path/path.dart' as path;
import 'package:serious_python/serious_python.dart';

import "flet_generated.dart";
import 'python.dart';

const bool isProduction = bool.fromEnvironment('dart.vm.product');

const String assetPath = 'app/app.zip';
const String pythonModuleName = "main";
const bool hideLoadingPage =
    bool.fromEnvironment("hideLoadingPage", defaultValue: false);
const String errorExitUrl = "";

String outLogFilename = "";

// globalvars
String _pageUrl = "";
String _assetsDir = "";
String _appDir = "";
Map<String, String> _environmentVariables = {};

class _BootState {
  final String message;
  final String? error;
  final bool done;

  const _BootState({this.message = "", this.error, this.done = false});
}

final ValueNotifier<_BootState> _bootStatus =
    ValueNotifier(const _BootState(message: "Preparando o IRIS..."));

void main() async {
  if (isProduction) {
    // ignore: avoid_returning_null_for_void
    debugPrint = (String? message, {int? wrapWidth}) => null;
  }

  runZonedGuarded(() async {
    WidgetsFlutterBinding.ensureInitialized();

    FletBackend.onAppReady = () {
      _bootStatus.value = const _BootState(done: true);
    };
    FletBackend.onAppError = (error) {
      _bootStatus.value = _BootState(error: error);
    };

    var extensions = getFletExtensions();
    for (var ext in extensions) {
      ext.ensureInitialized();
    }

    runApp(FletBootApp(extensions: extensions));

    try {
      await prepareApp();
      await runPythonApp();
    } catch (e, stack) {
      _bootStatus.value = _BootState(error: "$e\n$stack");
    }
  }, (Object exception, StackTrace stackTrace) {
    writeToLog("Unhandled exception: $exception\n$stackTrace");
  });
}

Future<void> prepareApp() async {
  _bootStatus.value = const _BootState(message: "Preparando o IRIS...");
  _appDir = await extractAssetZip(assetPath, checkHash: true);

  // set current directory to app path
  Directory.current = _appDir;

  _assetsDir = path.join(_appDir, "assets");

  outLogFilename = path.join(_appDir, "out.log");

  _environmentVariables["FLET_PLATFORM"] = defaultTargetPlatform.name;

  if (Platform.isWindows) {
    // use TCP port on Windows
    var tcpPort = await getUnusedPort();
    _pageUrl = "tcp://localhost:$tcpPort";
    _environmentVariables["FLET_SERVER_PORT"] = tcpPort.toString();
  } else {
    // use UDS on other platforms
    _pageUrl = "flet.sock";
    _environmentVariables["FLET_SERVER_UDS_PATH"] = _pageUrl;
  }

  var errorsFilename = path.join(_appDir, "error.log");
  _environmentVariables["FLET_ERROR_LOG"] = errorsFilename;
  final File errorLogFile = File(errorsFilename);

  errorLogFile.watch().listen((event) {
    if (event.type == FileSystemEvent.create ||
        event.type == FileSystemEvent.modify) {
      errorLogFile.readAsString().then((stderr) {
        writeToLog(stderr);
        _bootStatus.value = _BootState(error: stderr);
      });
    }
  });

  if (!await errorLogFile.exists()) {
    await errorLogFile.create();
  } else {
    await errorLogFile.writeAsString("");
  }
}

Future<void> runPythonApp() async {
  _bootStatus.value = const _BootState(message: "Preparando o IRIS...");

  var result = await runPythonScript([
    "-m",
    pythonModuleName,
  ], environmentVariables: _environmentVariables);

  debugPrint("runPythonApp result: $result");

  if (result != "") {
    writeToLog(result);
    _bootStatus.value = _BootState(error: result);
  }
}

Future writeToLog(String message) async {
  if (outLogFilename != "") {
    var f = File(outLogFilename);
    await f.writeAsString("$message\n", mode: FileMode.append, flush: true);
  }
}

Future<int> getUnusedPort() {
  return ServerSocket.bind(InternetAddress.anyIPv4, 0).then((socket) {
    var port = socket.port;
    socket.close();
    return port;
  });
}

class FletBootApp extends StatelessWidget {
  final List<FletExtension> extensions;

  const FletBootApp({super.key, required this.extensions});

  @override
  Widget build(BuildContext context) {
    return ValueListenableBuilder<_BootState>(
      valueListenable: _bootStatus,
      builder: (context, state, _) {
        return Stack(
          textDirection: TextDirection.ltr,
          children: [
            if (_pageUrl.isNotEmpty)
              FletApp(
                pageUrl: _pageUrl,
                assetsDir: _assetsDir,
                hideLoadingPage: true,
                extensions: extensions,
              ),
            if (!state.done) _BootOverlay(state: state),
          ],
        );
      },
    );
  }
}

class _IrisLogoPainter extends CustomPainter {
  @override
  void paint(Canvas canvas, Size size) {
    final cx = size.width / 2;
    final cy = size.height / 2;

    // 1. Esclera branca e contorno externo azul-marinho do olho do IRIS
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

    // 2. Íris azul vibrante (#1D5CD4) e meia-lua celeste (#60A5FA)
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

    // 3. Pupila azul-marinho escuro (#0B132B)
    final pupilRadius = irisRadius * 0.56;
    final pupilPaint = Paint()
      ..color = const Color(0xFF0B132B)
      ..style = PaintingStyle.fill
      ..isAntiAlias = true;
    canvas.drawCircle(Offset(cx, cy), pupilRadius, pupilPaint);

    // 4. Reflexo branco na pupila
    final highlightPaint = Paint()
      ..color = Colors.white
      ..style = PaintingStyle.fill
      ..isAntiAlias = true;
    canvas.drawCircle(
      Offset(cx + pupilRadius * 0.35, cy - pupilRadius * 0.35),
      pupilRadius * 0.28,
      highlightPaint,
    );

    // 5. Contorno do olho (#0B132B)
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

class _BootOverlay extends StatelessWidget {
  final _BootState state;

  const _BootOverlay({required this.state});

  @override
  Widget build(BuildContext context) {
    final isError = state.error != null;

    if (isError && isProduction && errorExitUrl != "") {
      Future.microtask(() {
        SeriousPython.terminate();
        openWebBrowser(errorExitUrl);
      });
      return const SizedBox.shrink();
    }

    if (hideLoadingPage && !isError) {
      return const SizedBox.shrink();
    }

    return MaterialApp(
      debugShowCheckedModeBanner: false,
      home: Scaffold(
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
                      // Topo: "MAIS CLAREZA, MAIS AUTONOMIA"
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

                      // Centro: Logotipo do olho do IRIS + Textos
                      Padding(
                        padding: const EdgeInsets.symmetric(horizontal: 32),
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
                                  borderRadius: BorderRadius.circular(24),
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

                      // Parte inferior: Barra de progresso azul + "Preparando o IRIS..."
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
                                  valueColor: AlwaysStoppedAnimation<Color>(
                                    Color(0xFF1D5CD4),
                                  ),
                                ),
                              ),
                            ),
                            const SizedBox(height: 12),
                            Text(
                              state.message.isNotEmpty
                                  ? state.message
                                  : "Preparando o IRIS...",
                              textAlign: TextAlign.center,
                              style: const TextStyle(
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
      ),
    );
  }
}
