/// Web stub — model downloads are not supported on web.
library;

Future<bool> ensureAllFilesAccess({bool promptIfMissing = true}) async => false;

Future<String> getModelsDir({bool requestPermission = false}) async =>
    '/web/models';

Future<String> getNpuLlmModelsDir({bool requestPermission = false}) async =>
    '/web/npu_llm';

Future<String> getSdModelsDir({bool requestPermission = false}) async =>
    '/web/sd_models';

Future<String> resolveExistingModelPath(String filename) async =>
    '/web/models/$filename';

Future<bool> isModelDownloaded(String path) async => false;

Future<List<String>> getDownloadedModels(String modelsDir) async => [];

Future<int> getModelSize(String path) async => 0;

Future<int> getRemoteFileSize(String url, {String? authToken}) async => 0;

Future<String> downloadModel({
  required String url,
  required String savePath,
  String? authToken,
  void Function(int received, int total)? onProgress,
}) async {
  return 'ERROR: Downloads not supported on web.';
}

void pauseDownload(String filename) {}

Future<void> deleteModel(String path) async {}
