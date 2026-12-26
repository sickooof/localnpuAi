import 'dart:async';
import 'dart:io' show File, Platform;
import 'package:dio/dio.dart';
import 'package:flutter/foundation.dart' show kIsWeb;
import 'package:flutter/services.dart';
import 'package:get/get.dart';
import 'app_log_service.dart';
import 'download_native.dart' if (dart.library.html) 'download_web.dart'
    as platform_dl;

class NightmareImageResult {
  final String imagePath;
  final String imageBase64;
  final int width;
  final int height;
  final int durationMs;
  final String backendType;
  final String modelId;

  const NightmareImageResult({
    required this.imagePath,
    required this.imageBase64,
    required this.width,
    required this.height,
    required this.durationMs,
    required this.backendType,
    required this.modelId,
  });
}

class NightmareSdModelInfo {
  final String id;
  final String label;
  final String path;
  final String backendType;
  final bool isDit;
  final int defaultWidth;
  final int defaultHeight;
  final int defaultSteps;
  final double defaultCfg;

  const NightmareSdModelInfo({
    required this.id,
    required this.label,
    required this.path,
    required this.backendType,
    required this.isDit,
    required this.defaultWidth,
    required this.defaultHeight,
    required this.defaultSteps,
    required this.defaultCfg,
  });

  factory NightmareSdModelInfo.fromMap(Map<dynamic, dynamic> map) {
    return NightmareSdModelInfo(
      id: map['id']?.toString() ?? '',
      label: map['label']?.toString() ?? '',
      path: map['path']?.toString() ?? '',
      backendType: map['backendType']?.toString() ?? 'sd15npu',
      isDit: map['isDit'] == true,
      defaultWidth: (map['defaultWidth'] as num?)?.toInt() ?? 512,
      defaultHeight: (map['defaultHeight'] as num?)?.toInt() ?? 512,
      defaultSteps: (map['defaultSteps'] as num?)?.toInt() ?? 20,
      defaultCfg: (map['defaultCfg'] as num?)?.toDouble() ?? 7.0,
    );
  }
}

class NightmareSdPreset {
  final String id;
  final String name;
  final String subtitle;
  final String sizeLabel;
  final String url;
  final String backendType;
  final int defaultSize;
  final int defaultSteps;

  const NightmareSdPreset({
    required this.id,
    required this.name,
    required this.subtitle,
    required this.sizeLabel,
    required this.url,
    required this.backendType,
    required this.defaultSize,
    required this.defaultSteps,
  });
}

/// Bridge to Nightmare Mobile's native Hexagon NPU Stable Diffusion / DiT
/// backend via `com.privatelm/nightmare_sd`.
class NightmareSdService extends GetxService {
  static const _channel = MethodChannel('com.privatelm/nightmare_sd');
  static const _progressChannel =
      EventChannel('com.privatelm/nightmare_sd/progress');

  /// Verified Hexagon V73 (SM8635 / 4 MB VTCM / QAIRT 2.51) NPU Image Presets.
  static const List<NightmareSdPreset> v73ImagePresets = [
    NightmareSdPreset(
      id: 'animagine_xl_31_8sgen3',
      name: 'Animagine XL 3.1 (QNN 2.51 · 8s Gen 3)',
      subtitle: 'Mr-J-369 QAIRT 2.51 SDXL build for SM8635 4MB VTCM',
      sizeLabel: '3.54 GB',
      url:
          'https://huggingface.co/Mr-J-369/SDXL-Qualcomm-8sGEN3/resolve/main/animagine-xl-3.1_qnn2.51_8sgen3.zip',
      backendType: 'sdxl',
      defaultSize: 1024,
      defaultSteps: 20,
    ),
    NightmareSdPreset(
      id: 'intorealism_ultra_v12_8sgen3',
      name: 'Intorealism Ultra v12 (QNN 2.51 · 8s Gen 3)',
      subtitle: 'Photorealistic QAIRT 2.51 SDXL build for SM8635 4MB VTCM',
      sizeLabel: '3.78 GB',
      url:
          'https://huggingface.co/Mr-J-369/SDXL-Qualcomm-8sGEN3/resolve/main/intorealismUltra_v12_qnn2.51_8sgen3.zip',
      backendType: 'sdxl',
      defaultSize: 1024,
      defaultSteps: 20,
    ),
    NightmareSdPreset(
      id: 'mopmix_lomoxl_dmd_8sgen3',
      name: 'MopMix LomoXL DMD (8-step Fast · 8s Gen 3)',
      subtitle: 'Fast DMD2 QAIRT 2.51 SDXL build for SM8635 4MB VTCM',
      sizeLabel: '3.78 GB',
      url:
          'https://huggingface.co/Mr-J-369/SDXL-Qualcomm-8sGEN3/resolve/main/mopMix-LomoXL_V10_DMD_qnn2.51_8sgen3.zip',
      backendType: 'sdxl',
      defaultSize: 1024,
      defaultSteps: 8,
    ),
    NightmareSdPreset(
      id: 'absolutereality_v181_min',
      name: 'AbsoluteReality 1.8.1 (_min · V73 Safe)',
      subtitle: 'SD 1.5 2MB VTCM archive (avoids 8MB VTCM / FP16 mismatch)',
      sizeLabel: '993 MB',
      url:
          'https://huggingface.co/xororz/sd-qnn/resolve/main/AbsoluteReality_qnn2.28_min.zip',
      backendType: 'sd15npu',
      defaultSize: 512,
      defaultSteps: 20,
    ),
    NightmareSdPreset(
      id: 'dreamshaper_v8_min',
      name: 'DreamShaper V8 (_min · V73 Safe)',
      subtitle: 'SD 1.5 2MB VTCM archive (avoids 8MB VTCM / FP16 mismatch)',
      sizeLabel: '1.15 GB',
      url:
          'https://huggingface.co/xororz/sd-qnn/resolve/main/DreamShaperV8_qnn2.28_min.zip',
      backendType: 'sd15npu',
      defaultSize: 512,
      defaultSteps: 20,
    ),
  ];

  bool get isSupported => !kIsWeb && Platform.isAndroid;

  final isGenerating = false.obs;
  final isPreparingRuntime = false.obs;
  final isImportingModel = false.obs;
  final importProgress = 0.0.obs;
  final importStatus = ''.obs;
  final statusText = ''.obs;
  final step = 0.obs;
  final totalSteps = 0.obs;
  final deviceCaps = <String, dynamic>{}.obs;
  final installedModels = <NightmareSdModelInfo>[].obs;
  final selectedModelId = ''.obs;
  final searchRoots = <String>[].obs;

  // User-configurable generation drawer parameters for /imagine
  final selectedSteps = 20.obs;
  final selectedWidth = 512.obs;
  final selectedHeight = 512.obs;
  final selectedSeed = RxnInt();
  final missingQnnBytes = 0.obs;
  final qnnRuntimeReady = false.obs;
  final runtimeStatusText = 'Prepare V73 NPU Runtime'.obs;

  StreamSubscription<dynamic>? _progressSub;
  CancelToken? _presetCancelToken;

  @override
  void onInit() {
    super.onInit();
    if (isSupported) {
      unawaited(refreshStatus());
    }
  }

  Future<void> refreshStatus() async {
    if (!isSupported) return;
    await probeDevice(measure: false);
    await listModels();
  }

  void selectModel(NightmareSdModelInfo model) {
    selectedModelId.value = model.id;
    selectedSteps.value = model.defaultSteps;
    selectedWidth.value = model.defaultWidth;
    selectedHeight.value = model.defaultHeight;
  }

  Future<Map<String, dynamic>> probeDevice({bool measure = false}) async {
    if (!isSupported) return const {};
    try {
      final res = await _channel.invokeMapMethod<String, dynamic>(
        'probeDevice',
        {'measure': measure},
      );
      if (res != null) {
        deviceCaps.assignAll(res);
        final roots = res['modelSearchRoots'];
        if (roots is List) {
          searchRoots.assignAll(roots.map((e) => e.toString()));
        }
        final missing = (res['missingQnnBytes'] as num?)?.toInt() ?? 0;
        missingQnnBytes.value = missing;
        qnnRuntimeReady.value = missing == 0;
        final arch = (res['arch'] as num?)?.toInt() ?? 73;
        final soc = res['soc']?.toString() ?? '';
        final chipTag = soc.isNotEmpty ? '$soc · V$arch' : 'V$arch';
        if (missing == 0) {
          runtimeStatusText.value = 'V$arch NPU Runtime Ready ($chipTag)';
        } else {
          final mb = (missing / (1000 * 1000)).ceil();
          runtimeStatusText.value = 'Prepare V$arch NPU Runtime (~$mb MB)';
        }
        return res;
      }
    } catch (e) {
      Get.find<AppLogService>()
          .error('[NightmareSD] probeDevice failed', details: e);
    }
    return const {};
  }

  Future<bool> prepareQnnRuntime({
    void Function(String status, int doneBytes, int totalBytes)? onProgress,
  }) async {
    if (!isSupported) return false;
    isPreparingRuntime.value = true;
    statusText.value = 'Preparing QAIRT 2.51 NPU runtime...';
    runtimeStatusText.value = 'Preparing V73 NPU Runtime…';
    final sub = _progressChannel.receiveBroadcastStream().listen((event) {
      if (event is Map && event['phase'] == 'runtime') {
        final s = event['status']?.toString() ?? '';
        final done = (event['doneBytes'] as num?)?.toInt() ?? 0;
        final total = (event['totalBytes'] as num?)?.toInt() ?? 0;
        final pct = total > 0 ? ' ${(done * 100 / total).round()}%' : '';
        statusText.value = '$s$pct';
        runtimeStatusText.value = '$s$pct';
        onProgress?.call(s, done, total);
      }
    });
    try {
      await _channel.invokeMapMethod<String, dynamic>('prepareQnnRuntime');
      await probeDevice(measure: false);
      return true;
    } catch (e) {
      runtimeStatusText.value = 'Runtime prepare failed — tap to retry';
      Get.find<AppLogService>()
          .error('[NightmareSD] prepareQnnRuntime failed', details: e);
      return false;
    } finally {
      await sub.cancel();
      isPreparingRuntime.value = false;
    }
  }

  Future<List<NightmareSdModelInfo>> listModels() async {
    if (!isSupported) return const [];
    try {
      final res =
          await _channel.invokeMapMethod<String, dynamic>('listModels');
      final rawModels = res?['models'];
      final rawRoots = res?['searchRoots'];
      if (rawRoots is List) {
        searchRoots.assignAll(rawRoots.map((e) => e.toString()));
      }
      if (rawModels is List) {
        final parsed = rawModels
            .whereType<Map>()
            .map(NightmareSdModelInfo.fromMap)
            .toList();
        installedModels.assignAll(parsed);
        if (selectedModelId.value.isEmpty && parsed.isNotEmpty) {
          selectModel(parsed.first);
        }
        return parsed;
      }
    } catch (e) {
      Get.find<AppLogService>()
          .error('[NightmareSD] listModels failed', details: e);
    }
    return const [];
  }

  Future<NightmareSdModelInfo> registerSdFolder(String dirPath) async {
    if (!isSupported) {
      throw StateError('Only supported on Android.');
    }
    await platform_dl.ensureAllFilesAccess();
    isImportingModel.value = true;
    importProgress.value = 0.0;
    importStatus.value = 'Registering model folder…';
    try {
      final res = await _channel.invokeMapMethod<String, dynamic>(
        'registerModelFolder',
        {'dirPath': dirPath},
      );
      final rawList = res?['models'];
      if (rawList is List) {
        installedModels.assignAll(
          rawList.whereType<Map>().map(NightmareSdModelInfo.fromMap),
        );
      }
      final rawModel = res?['model'];
      if (rawModel is Map) {
        final info = NightmareSdModelInfo.fromMap(rawModel);
        selectModel(info);
        return info;
      }
      throw StateError('Failed to register $dirPath');
    } finally {
      isImportingModel.value = false;
      importStatus.value = '';
    }
  }

  Future<NightmareSdModelInfo> importSdZip(String zipPath,
      {String? modelName}) async {
    if (!isSupported) {
      throw StateError('Only supported on Android.');
    }
    await platform_dl.ensureAllFilesAccess();
    isImportingModel.value = true;
    importProgress.value = 0.0;
    importStatus.value = 'Extracting into PrivateLM/sd_models/…';
    final sub = _progressChannel.receiveBroadcastStream().listen((event) {
      if (event is Map && event['phase'] == 'import') {
        importStatus.value =
            event['status']?.toString() ?? 'Extracting model archive…';
      }
    });
    try {
      final res = await _channel.invokeMapMethod<String, dynamic>(
        'importModelZip',
        {
          'zipPath': zipPath,
          if (modelName != null && modelName.trim().isNotEmpty)
            'modelName': modelName.trim(),
        },
      );
      final rawList = res?['models'];
      if (rawList is List) {
        installedModels.assignAll(
          rawList.whereType<Map>().map(NightmareSdModelInfo.fromMap),
        );
      }
      final rawModel = res?['model'];
      if (rawModel is Map) {
        final info = NightmareSdModelInfo.fromMap(rawModel);
        selectModel(info);
        return info;
      }
      throw StateError('Failed to extract $zipPath');
    } finally {
      await sub.cancel();
      isImportingModel.value = false;
      importStatus.value = '';
      importProgress.value = 0.0;
    }
  }

  Future<NightmareSdModelInfo> downloadAndInstallPreset(
      NightmareSdPreset preset) async {
    if (!isSupported) {
      throw StateError('Only supported on Android.');
    }
    final sdDir = await platform_dl.getSdModelsDir(requestPermission: true);
    final filename = Uri.parse(preset.url).pathSegments.last;
    final tempZip = File('$sdDir/$filename.part');
    final finalZip = File('$sdDir/$filename');

    isImportingModel.value = true;
    importProgress.value = 0.0;
    importStatus.value = 'Downloading ${preset.name}…';
    final cancelToken = CancelToken();
    _presetCancelToken = cancelToken;

    try {
      await Dio().download(
        preset.url,
        tempZip.path,
        cancelToken: cancelToken,
        onReceiveProgress: (received, total) {
          if (total > 0) {
            importProgress.value = (received / total).clamp(0.0, 1.0);
            final pct = (importProgress.value * 100).round();
            final mb = (received / (1024 * 1024)).toStringAsFixed(1);
            importStatus.value = 'Downloading ${preset.name}: $pct% ($mb MB)';
          }
        },
      );
      if (await finalZip.exists()) await finalZip.delete();
      await tempZip.rename(finalZip.path);
      final info = await importSdZip(finalZip.path, modelName: filename);
      if (await finalZip.exists()) await finalZip.delete();
      return info;
    } finally {
      _presetCancelToken = null;
      if (await tempZip.exists()) {
        await tempZip.delete().catchError((_) => tempZip);
      }
      isImportingModel.value = false;
      importStatus.value = '';
      importProgress.value = 0.0;
    }
  }

  void cancelPresetDownload() {
    _presetCancelToken?.cancel('cancelled');
  }

  Future<NightmareImageResult> generateImage({
    required String prompt,
    String negativePrompt = '',
    String? modelId,
    String? modelDir,
    int? steps,
    double? cfg,
    int? seed,
    int? width,
    int? height,
    String? scheduler,
    void Function(int step, int totalSteps, String status)? onProgress,
  }) async {
    if (!isSupported) {
      throw StateError('Nightmare NPU SD is only supported on Android.');
    }

    isGenerating.value = true;
    final effectiveSteps = steps ?? selectedSteps.value;
    final effectiveWidth = width ?? selectedWidth.value;
    final effectiveHeight = height ?? selectedHeight.value;
    final effectiveSeed = seed ?? selectedSeed.value;

    step.value = 0;
    totalSteps.value = effectiveSteps;
    statusText.value = 'Starting Hexagon NPU SD backend...';

    await _progressSub?.cancel();
    _progressSub = _progressChannel.receiveBroadcastStream().listen((event) {
      if (event is! Map) return;
      final phase = event['phase']?.toString();
      if (phase == 'generate') {
        final s = (event['step'] as num?)?.toInt() ?? 0;
        final t = (event['totalSteps'] as num?)?.toInt() ?? 0;
        final st = event['status']?.toString() ?? '';
        step.value = s;
        if (t > 0) totalSteps.value = t;
        if (st.isNotEmpty) statusText.value = st;
        onProgress?.call(s, t, st);
      } else if (phase == 'runtime') {
        final st = event['status']?.toString() ?? '';
        if (st.isNotEmpty) statusText.value = st;
        onProgress?.call(0, totalSteps.value, st);
      }
    });

    try {
      final res = await _channel.invokeMapMethod<String, dynamic>(
        'generateImage',
        {
          'prompt': prompt,
          'negativePrompt': negativePrompt,
          if ((modelId ?? selectedModelId.value).isNotEmpty)
            'modelId': modelId ?? selectedModelId.value,
          if (modelDir != null && modelDir.isNotEmpty) 'modelDir': modelDir,
          'steps': effectiveSteps,
          if (cfg != null) 'cfg': cfg,
          if (effectiveSeed != null) 'seed': effectiveSeed,
          'width': effectiveWidth,
          'height': effectiveHeight,
          if (scheduler != null && scheduler.isNotEmpty) 'scheduler': scheduler,
        },
      );

      if (res == null) {
        throw StateError('Empty response from com.privatelm/nightmare_sd');
      }
      return NightmareImageResult(
        imagePath: res['imagePath']?.toString() ?? '',
        imageBase64: res['imageBase64']?.toString() ?? '',
        width: (res['width'] as num?)?.toInt() ?? effectiveWidth,
        height: (res['height'] as num?)?.toInt() ?? effectiveHeight,
        durationMs: (res['durationMs'] as num?)?.toInt() ?? 0,
        backendType: res['backendType']?.toString() ?? 'sd15npu',
        modelId: res['modelId']?.toString() ?? '',
      );
    } finally {
      await _progressSub?.cancel();
      _progressSub = null;
      isGenerating.value = false;
      statusText.value = '';
    }
  }

  Future<void> stopGeneration() async {
    if (!isSupported) return;
    try {
      await _channel.invokeMethod('stopGeneration');
    } catch (_) {}
  }

  Future<void> stopBackend() async {
    if (!isSupported) return;
    try {
      await _channel.invokeMethod('stopBackend');
    } catch (_) {}
  }

  @override
  void onClose() {
    _progressSub?.cancel();
    super.onClose();
  }
}
