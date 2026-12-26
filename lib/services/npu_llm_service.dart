import 'dart:async';
import 'dart:io' show Directory, File, Platform;
import 'package:dio/dio.dart';
import 'package:flutter/foundation.dart' show kIsWeb;
import 'package:flutter/services.dart';
import 'package:get/get.dart';
import 'package:path_provider/path_provider.dart';
import 'app_log_service.dart';
import 'download_native.dart' if (dart.library.html) 'download_web.dart'
    as platform_dl;
import 'hive_service.dart';

class NpuLlmModelInfo {
  final String name;
  final String path;
  final String tokenizerPath;
  final String decoderVersion;
  final int sizeBytes;

  const NpuLlmModelInfo({
    required this.name,
    required this.path,
    required this.tokenizerPath,
    required this.decoderVersion,
    required this.sizeBytes,
  });

  factory NpuLlmModelInfo.fromMap(Map<dynamic, dynamic> map) {
    return NpuLlmModelInfo(
      name: map['name']?.toString() ?? '',
      path: map['path']?.toString() ?? '',
      tokenizerPath: map['tokenizerPath']?.toString() ?? '',
      decoderVersion: map['decoderVersion']?.toString() ?? 'qwen3',
      sizeBytes: (map['sizeBytes'] as num?)?.toInt() ?? 0,
    );
  }
}

class NpuLlmPreset {
  final String name;
  final String subtitle;
  final String repoOrUrl;
  final bool isDirectGguf;
  final int requiredVtcmMb;
  final int? targetArch;

  const NpuLlmPreset({
    required this.name,
    required this.subtitle,
    required this.repoOrUrl,
    this.isDirectGguf = false,
    this.requiredVtcmMb = 0,
    this.targetArch,
  });
}

/// Bridge to ExecuTorch QNN (`qnn_llama_runner` `a1430ab` / QAIRT
/// `v2.44.0.260225` Hexagon V73 runtime) via `com.privatelm/npu_llm`.
class NpuLlmService extends GetxService {
  static const _channel = MethodChannel('com.privatelm/npu_llm');
  static const _streamChannel = EventChannel('com.privatelm/npu_llm/stream');
  static const _keyRegisteredBundles = 'registered_npu_llm_paths';

  /// Verified K9FxNa ExecuTorch QNN Hexagon NPU `.pte` presets + SM8635 GGUF
  /// fast CPU/Vulkan alternatives.
  static const List<NpuLlmPreset> presets = [
    NpuLlmPreset(
      name: 'Qwen3 0.6B Q4_0 (GGUF · Recommended for SM8635)',
      subtitle: 'ggml-org Q4_0 GGUF (~400 MB) · runs cleanly on SM8635',
      repoOrUrl:
          'https://huggingface.co/ggml-org/Qwen3-0.6B-GGUF/resolve/main/Qwen3-0.6B-Q4_0.gguf',
      isDirectGguf: true,
    ),
    NpuLlmPreset(
      name: 'Qwen3 1.7B Q4_0 (GGUF · Recommended for SM8635)',
      subtitle: 'unsloth Q4_0 GGUF (~1.1 GB) · runs cleanly on SM8635',
      repoOrUrl:
          'https://huggingface.co/unsloth/Qwen3-1.7B-GGUF/resolve/main/Qwen3-1.7B-Q4_0.gguf',
      isDirectGguf: true,
    ),
    NpuLlmPreset(
      name: 'Qwen3 0.6B Hybrid · SM8550 (.pte)',
      subtitle:
          'K9FxNa/Qwen3-0.6B-SM8550-Hybrid (~725 MB · SM8550/8650/8750)',
      repoOrUrl: 'K9FxNa/Qwen3-0.6B-SM8550-Hybrid',
      requiredVtcmMb: 8,
      targetArch: 73,
    ),
    NpuLlmPreset(
      name: 'Qwen3 0.6B Hybrid · Hexagon V69 (.pte)',
      subtitle:
          'K9FxNa/Qwen3-0.6B-SM8450-Hybrid (~945 MB · Snapdragon 8/8+ Gen 1)',
      repoOrUrl: 'K9FxNa/Qwen3-0.6B-SM8450-Hybrid',
      requiredVtcmMb: 8,
      targetArch: 69,
    ),
  ];

  bool get isSupported => !kIsWeb && Platform.isAndroid;

  final isInitialized = false.obs;
  final isModelLoaded = false.obs;
  final isGenerating = false.obs;
  final loadedModelPath = ''.obs;
  final lastLoadError = ''.obs;
  final detectedSoc = ''.obs;
  final detectedArch = 73.obs;
  final maxVtcmMb = 4.obs;
  final runtimeVersion = ''.obs;
  final recommendedRepo = ''.obs;
  final tokensPerSecond = 0.0.obs;
  final discoveredModels = <NpuLlmModelInfo>[].obs;
  final searchRoots = <String>[].obs;

  @override
  void onInit() {
    super.onInit();
    if (isSupported) {
      unawaited(probeChipset());
    }
  }

  String presetIncompatibilityBadge(NpuLlmPreset preset) {
    if (preset.isDirectGguf) return '';
    final soc = detectedSoc.value.isNotEmpty ? detectedSoc.value : 'SM8635';
    final vtcm = maxVtcmMb.value;
    if (preset.requiredVtcmMb > vtcm) {
      return 'Requires ${preset.requiredVtcmMb} MB VTCM · Incompatible with $soc';
    }
    if (preset.targetArch != null &&
        preset.targetArch != detectedArch.value &&
        !(preset.targetArch == 73 && detectedArch.value >= 73)) {
      return 'Targets Hexagon V${preset.targetArch} · Incompatible with V${detectedArch.value}';
    }
    return '';
  }

  bool isPresetCompatible(NpuLlmPreset preset) =>
      presetIncompatibilityBadge(preset).isEmpty;

  final isDownloadingRepo = false.obs;
  final repoDownloadStatus = ''.obs;
  final repoDownloadProgress = 0.0.obs;
  CancelToken? _repoCancelToken;

  List<String> _savedCustomPaths() {
    if (!Get.isRegistered<HiveService>()) return const [];
    final raw =
        Get.find<HiveService>().getSetting<List>(_keyRegisteredBundles) ??
            const [];
    return raw.map((e) => e.toString()).where((e) => e.isNotEmpty).toList();
  }

  Future<void> _saveCustomPaths(List<String> paths) async {
    if (!Get.isRegistered<HiveService>()) return;
    await Get.find<HiveService>()
        .setSetting(_keyRegisteredBundles, paths.toSet().toList());
  }

  String? _findPteInDir(Directory dir) {
    if (!dir.existsSync()) return null;
    for (final entity in dir.listSync(followLinks: false)) {
      if (entity is File && entity.path.toLowerCase().endsWith('.pte')) {
        return entity.path;
      }
    }
    return null;
  }

  String? _findTokenizerForPte(File pteFile) {
    final dir = pteFile.parent;
    final stem = pteFile.path
        .split('/')
        .last
        .replaceAll(RegExp(r'\.pte$', caseSensitive: false), '');
    for (final name in [
      'tokenizer.json',
      'tokenizer.model',
      'tokenizer.bin',
      '${stem}_tokenizer.json',
      '${stem}_tokenizer.model',
    ]) {
      final f = File('${dir.path}/$name');
      if (f.existsSync()) return f.path;
    }
    try {
      for (final f in dir.listSync(followLinks: false).whereType<File>()) {
        final lower = f.path.split('/').last.toLowerCase();
        if (lower == 'tokenizer.json' || lower.endsWith('.model')) {
          return f.path;
        }
      }
    } catch (_) {}
    return null;
  }

  /// Registers either a `.pte` file or a folder containing `*.pte` + `tokenizer.json`.
  Future<String?> registerBundleOrPte(String path) async {
    final trimmed = path.trim();
    if (trimmed.isEmpty) return 'No file or folder selected.';

    File? pteFile;
    if (trimmed.toLowerCase().endsWith('.pte')) {
      pteFile = File(trimmed);
    } else {
      final dir = Directory(trimmed);
      if (!await dir.exists()) return 'Selected folder does not exist.';
      var found = _findPteInDir(dir);
      if (found == null) {
        await for (final child in dir.list(followLinks: false)) {
          if (child is Directory) {
            found = _findPteInDir(child);
            if (found != null) break;
          }
        }
      }
      if (found != null) pteFile = File(found);
    }

    if (pteFile == null || !await pteFile.exists()) {
      return 'No .pte model found in $trimmed.';
    }
    if (_findTokenizerForPte(pteFile) == null) {
      return 'Missing tokenizer.json / tokenizer.model next to ${pteFile.path.split('/').last}.';
    }

    final saved = [..._savedCustomPaths()];
    if (!saved.contains(pteFile.path)) {
      saved.add(pteFile.path);
      await _saveCustomPaths(saved);
    }
    await listModels();
    return null;
  }

  /// Downloads a Hugging Face ExecuTorch QNN `.pte` bundle (`owner/repo`, e.g.
  /// `K9FxNa/Qwen3-0.6B-SM8550-Hybrid`) into
  /// `/storage/emulated/0/Download/PrivateLM/npu_llm/<repo_name>`
  /// (skipping redundant `qnn_llama_runner.zip` since the runner is bundled).
  Future<String> downloadHuggingFaceBundle(String repoInput) async {
    var repoId = repoInput.trim();
    if (repoId.startsWith('https://huggingface.co/')) {
      repoId = repoId.substring('https://huggingface.co/'.length);
    }
    repoId = repoId.replaceAll(RegExp(r'^/+|/+$'), '');
    if (!repoId.contains('/') || repoId.split('/').length < 2) {
      throw ArgumentError('Enter a valid Hugging Face repo ID (owner/repo).');
    }
    final parts = repoId.split('/');
    repoId = '${parts[0]}/${parts[1]}';
    final repoName = parts[1];

    final baseDir =
        await platform_dl.getNpuLlmModelsDir(requestPermission: true);
    final targetDir = Directory('$baseDir/$repoName');
    await targetDir.create(recursive: true);

    isDownloadingRepo.value = true;
    repoDownloadProgress.value = 0.0;
    repoDownloadStatus.value = 'Inspecting $repoId…';
    final cancelToken = CancelToken();
    _repoCancelToken = cancelToken;
    final dio = Dio();

    try {
      final treeResp = await dio.get<List<dynamic>>(
        'https://huggingface.co/api/models/$repoId/tree/main?recursive=true',
        cancelToken: cancelToken,
        options: Options(followRedirects: true),
      );
      final entries = (treeResp.data ?? const [])
          .whereType<Map>()
          .where((e) => e['type'] == 'file' && e['path'] != null)
          .where((e) {
            final p = e['path'].toString().toLowerCase();
            // Runner binary + QNN runtime libs are already bundled in-app
            if (p.endsWith('qnn_llama_runner.zip')) return false;
            return p.endsWith('.pte') ||
                p.endsWith('tokenizer.json') ||
                p.endsWith('tokenizer.model') ||
                p.endsWith('tokenizer_config.json') ||
                p.endsWith('special_tokens_map.json') ||
                p.endsWith('added_tokens.json') ||
                p.endsWith('vocab.json') ||
                p.endsWith('merges.txt') ||
                p.endsWith('chat_template.jinja');
          })
          .toList();
      if (entries.isEmpty) {
        throw StateError('No .pte or tokenizer files found in $repoId.');
      }

      var totalBytes = 0;
      for (final e in entries) {
        totalBytes += (e['size'] as num?)?.toInt() ?? 0;
      }
      var completedBytes = 0;

      for (var i = 0; i < entries.length; i++) {
        final entry = entries[i];
        final relPath = entry['path'].toString();
        final fileSize = (entry['size'] as num?)?.toInt() ?? 0;
        final destFile = File('${targetDir.path}/$relPath');
        await destFile.parent.create(recursive: true);

        if (await destFile.exists() &&
            fileSize > 0 &&
            await destFile.length() == fileSize) {
          completedBytes += fileSize;
          if (totalBytes > 0) {
            repoDownloadProgress.value =
                (completedBytes / totalBytes).clamp(0.0, 1.0);
          }
          continue;
        }

        final partFile = File('${destFile.path}.part');
        repoDownloadStatus.value =
            'Downloading (${i + 1}/${entries.length}): $relPath';
        final url = 'https://huggingface.co/$repoId/resolve/main/$relPath';
        await dio.download(
          url,
          partFile.path,
          cancelToken: cancelToken,
          onReceiveProgress: (received, total) {
            if (totalBytes > 0) {
              repoDownloadProgress.value =
                  ((completedBytes + received) / totalBytes).clamp(0.0, 1.0);
            } else if (total > 0) {
              repoDownloadProgress.value =
                  ((i + (received / total)) / entries.length).clamp(0.0, 1.0);
            }
          },
        );
        if (await destFile.exists()) await destFile.delete();
        await partFile.rename(destFile.path);
        completedBytes += fileSize > 0 ? fileSize : await destFile.length();
      }

      final err = await registerBundleOrPte(targetDir.path);
      if (err != null) {
        await listModels();
      }
      repoDownloadProgress.value = 1.0;
      repoDownloadStatus.value = 'Downloaded $repoName';
      return targetDir.path;
    } finally {
      _repoCancelToken = null;
      isDownloadingRepo.value = false;
    }
  }

  void cancelRepoDownload() {
    _repoCancelToken?.cancel('cancelled');
    isDownloadingRepo.value = false;
    repoDownloadStatus.value = '';
  }

  Future<Map<String, dynamic>> probeChipset() async {
    if (!isSupported) return const {};
    try {
      final res =
          await _channel.invokeMapMethod<String, dynamic>('probeChipset');
      if (res != null) {
        isInitialized.value = res['runtimeReady'] == true;
        detectedSoc.value = res['soc']?.toString() ?? '';
        detectedArch.value = (res['arch'] as num?)?.toInt() ?? 73;
        maxVtcmMb.value = (res['maxVtcmMb'] as num?)?.toInt() ??
            ((res['vtcmMb'] as num?)?.toInt() ?? 4);
        runtimeVersion.value = res['runtimeVersion']?.toString() ?? '';
        recommendedRepo.value = res['recommendedRepo']?.toString() ?? '';
        return res;
      }
    } catch (e) {
      Get.find<AppLogService>()
          .error('[NpuLlm] probeChipset failed', details: e);
    }
    return const {};
  }

  Future<List<NpuLlmModelInfo>> listModels() async {
    if (!isSupported) return const [];
    final byPath = <String, NpuLlmModelInfo>{};

    try {
      await probeChipset();
      final res =
          await _channel.invokeMapMethod<String, dynamic>('listModels');
      final rawRoots = res?['searchRoots'];
      if (rawRoots is List) {
        searchRoots.assignAll(rawRoots.map((e) => e.toString()));
      }
      final rawModels = res?['models'];
      if (rawModels is List) {
        for (final item in rawModels.whereType<Map>()) {
          final info = NpuLlmModelInfo.fromMap(item);
          if (info.path.isNotEmpty) byPath[info.path] = info;
        }
      }
    } catch (e) {
      Get.find<AppLogService>().error('[NpuLlm] listModels failed', details: e);
    }

    try {
      final docsDir = await getApplicationDocumentsDirectory();
      final extraRoots = <String>{
        '/storage/emulated/0/Download/PrivateLM/npu_llm',
        await platform_dl.getNpuLlmModelsDir(),
        '${docsDir.path}/npu_llm',
      };
      final candidates = <String>{
        ..._savedCustomPaths(),
      };
      for (final root in extraRoots) {
        final d = Directory(root);
        if (!await d.exists()) continue;
        await for (final entity in d.list(followLinks: false)) {
          if (entity is File && entity.path.toLowerCase().endsWith('.pte')) {
            candidates.add(entity.path);
          } else if (entity is Directory) {
            final nested = _findPteInDir(entity);
            if (nested != null) candidates.add(nested);
          }
        }
      }
      for (final p in candidates) {
        if (byPath.containsKey(p)) continue;
        final f = File(p);
        if (!await f.exists()) continue;
        final tok = _findTokenizerForPte(f);
        if (tok == null) continue;
        final size = await f.length() + await File(tok).length();
        final parentName = f.parent.path.split('/').last;
        final fileName = f.path.split('/').last;
        final lower = '$parentName $fileName'.toLowerCase();
        byPath[p] = NpuLlmModelInfo(
          name: parentName == 'npu_llm'
              ? fileName.replaceAll(RegExp(r'\.pte$', caseSensitive: false), '')
              : parentName,
          path: p,
          tokenizerPath: tok,
          decoderVersion: lower.contains('llama3') || lower.contains('llama-3')
              ? 'llama3'
              : lower.contains('qwen2.5') || lower.contains('qwen2_5')
                  ? 'qwen2_5'
                  : 'qwen3',
          sizeBytes: size,
        );
      }
    } catch (_) {}

    final list = byPath.values.toList()
      ..sort((a, b) => a.name.toLowerCase().compareTo(b.name.toLowerCase()));
    discoveredModels.assignAll(list);
    return list;
  }

  Future<bool> loadModel({
    required String modelPath,
    String? tokenizerPath,
    String? decoderVersion,
    int nCtx = 512,
  }) async {
    if (!isSupported) return false;
    lastLoadError.value = '';
    await platform_dl.ensureAllFilesAccess(promptIfMissing: false);
    try {
      final res = await _channel.invokeMapMethod<String, dynamic>(
        'loadModel',
        {
          'modelPath': modelPath,
          if (tokenizerPath != null && tokenizerPath.isNotEmpty)
            'tokenizerPath': tokenizerPath,
          if (decoderVersion != null && decoderVersion.isNotEmpty)
            'decoderVersion': decoderVersion,
          'nCtx': nCtx,
        },
      );
      final ok = res?['loaded'] == true;
      isModelLoaded.value = ok;
      isInitialized.value = ok || isInitialized.value;
      loadedModelPath.value = ok ? modelPath : '';
      return ok;
    } on PlatformException catch (e) {
      lastLoadError.value = e.message ?? e.code;
      isModelLoaded.value = false;
      loadedModelPath.value = '';
      return false;
    }
  }

  String _composeRunnerPrompt(
    String prompt,
    List<Map<String, String>>? conversationHistory, {
    int maxPromptChars = 900,
  }) {
    final cleanPrompt = prompt.trim();
    if (conversationHistory == null || conversationHistory.isEmpty) {
      return cleanPrompt;
    }
    final turns = <Map<String, String>>[];
    for (final m in conversationHistory) {
      final content = (m['content'] ?? '').trim();
      if (content.isEmpty) continue;
      // Never feed previous runner error dumps back into the NPU prompt buffer.
      if (content.startsWith('ERROR:') ||
          content.contains('[runtimeDir=') ||
          content.contains('QnnDsp <E>:') ||
          content.contains('qnn_llama_runner exited')) {
        continue;
      }
      turns.add({'role': m['role'] ?? 'user', 'content': content});
    }
    if (turns.isNotEmpty &&
        turns.last['role'] == 'user' &&
        turns.last['content'] == cleanPrompt) {
      turns.removeLast();
    }
    if (turns.isEmpty) return cleanPrompt;

    // Keep only recent turns fitting comfortably inside the 512-ctx hybrid
    // prefill limit (context_len - ar_len = 448 tokens).
    const header = 'Conversation so far:\n';
    final footer = '\nCurrent question:\n$cleanPrompt';
    var budget = maxPromptChars - header.length - footer.length;
    if (budget <= 0) return cleanPrompt;

    final kept = <String>[];
    for (var i = turns.length - 1; i >= 0 && kept.length < 4; i--) {
      final t = turns[i];
      final who = t['role'] == 'assistant' ? 'Assistant' : 'User';
      final text = t['content']!
          .replaceAll(RegExp(r'<think>[\s\S]*?</think>\s*'), '')
          .trim();
      if (text.isEmpty) continue;
      final line = '$who: $text\n';
      if (line.length > budget) {
        if (kept.isEmpty && budget > 40) {
          final allowed = budget - who.length - 4;
          kept.add('$who: ${text.substring(text.length - allowed)}\n');
        }
        break;
      }
      kept.add(line);
      budget -= line.length;
    }
    if (kept.isEmpty) return cleanPrompt;
    return '$header${kept.reversed.join()}$footer';
  }

  Future<String> generateStream({
    required String prompt,
    String? systemPrompt,
    List<Map<String, String>>? conversationHistory,
    int seqLen = 512,
    double temperature = 0.7,
    void Function(String token)? onToken,
  }) async {
    if (!isSupported) {
      return 'ERROR: NPU LLM runner is only supported on Android.';
    }
    if (!isModelLoaded.value) {
      return 'ERROR: No NPU LLM .pte bundle is loaded.';
    }

    isGenerating.value = true;
    tokensPerSecond.value = 0.0;
    final completer = Completer<String>();
    final buffer = StringBuffer();

    late StreamSubscription<dynamic> sub;
    sub = _streamChannel.receiveBroadcastStream().listen(
      (event) {
        if (event is! Map) return;
        final type = event['type']?.toString();
        final tps = (event['tokensPerSecond'] as num?)?.toDouble() ?? 0.0;
        if (tps > 0) tokensPerSecond.value = tps;

        if (type == 'token') {
          final text = event['text']?.toString() ?? '';
          if (text.isEmpty) return;
          buffer.write(text);
          onToken?.call(text);
        } else if (type == 'done') {
          if (!completer.isCompleted) completer.complete(buffer.toString());
        } else if (type == 'error') {
          final msg = event['message']?.toString() ?? 'NPU LLM runner error';
          if (!completer.isCompleted) {
            completer.complete(
              buffer.isNotEmpty ? buffer.toString() : 'ERROR: $msg',
            );
          }
        }
      },
      onError: (err) {
        if (!completer.isCompleted) {
          completer.complete(
            buffer.isNotEmpty ? buffer.toString() : 'ERROR: $err',
          );
        }
      },
    );

    try {
      final runnerPrompt = _composeRunnerPrompt(prompt, conversationHistory);
      await _channel.invokeMapMethod<String, dynamic>(
        'generateStream',
        {
          'prompt': runnerPrompt,
          if (systemPrompt != null && systemPrompt.trim().isNotEmpty)
            'systemPrompt': systemPrompt.trim(),
          'seqLen': seqLen.clamp(128, 1024),
          'temperature': temperature,
        },
      );
      return await completer.future.timeout(
        const Duration(minutes: 5),
        onTimeout: () {
          unawaited(stopStream());
          return buffer.isNotEmpty
              ? buffer.toString()
              : 'ERROR: NPU LLM generation timed out.';
        },
      );
    } finally {
      await sub.cancel();
      isGenerating.value = false;
    }
  }

  Future<void> stopStream() async {
    if (!isSupported) return;
    try {
      await _channel.invokeMethod('stopStream');
    } catch (_) {}
    isGenerating.value = false;
  }

  Future<void> reset() async {
    if (!isSupported) return;
    try {
      await _channel.invokeMethod('reset');
    } catch (_) {}
  }

  Future<void> unloadModel() async {
    if (!isSupported) return;
    try {
      await _channel.invokeMethod('unloadModel');
    } catch (_) {}
    isModelLoaded.value = false;
    loadedModelPath.value = '';
  }
}
