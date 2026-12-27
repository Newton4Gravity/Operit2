// ignore_for_file: file_names

import 'dart:convert';

import 'package:flutter/services.dart';

/// Dart wrapper for the Dev Box methods on the operit/runtime channel.
class DevBoxChannel {
  const DevBoxChannel();

  static const MethodChannel _channel = MethodChannel('operit/runtime');

  Future<Map<String, dynamic>> start() async {
    final result = await _channel.invokeMapMethod<String, dynamic>(
      'devBoxStart',
    );
    return result ?? <String, dynamic>{};
  }

  Future<Map<String, dynamic>> stop() async {
    final result = await _channel.invokeMapMethod<String, dynamic>(
      'devBoxStop',
    );
    return result ?? <String, dynamic>{};
  }

  Future<Map<String, dynamic>> status() async {
    final result = await _channel.invokeMapMethod<String, dynamic>(
      'devBoxStatus',
    );
    return result ?? <String, dynamic>{};
  }

  Future<String> logs({int maxBytes = 16384}) async {
    final result = await _channel.invokeMethod<String>(
      'devBoxLogs',
      <String, dynamic>{'maxBytes': maxBytes},
    );
    return result ?? '';
  }

  /// Imports pairing state files by exact name. Bytes are base64-encoded
  /// for the channel; contents are never logged on either side.
  Future<Map<String, dynamic>> importState(
    Map<String, List<int>> files,
  ) async {
    final encoded = files.map(
      (name, bytes) => MapEntry(name, base64Encode(bytes)),
    );
    final result = await _channel.invokeMapMethod<String, dynamic>(
      'devBoxImportState',
      <String, dynamic>{'files': encoded},
    );
    return result ?? <String, dynamic>{};
  }

  /// Folder import: native SAF folder pick + scan for the state files,
  /// then the same atomic import as [importState].
  Future<Map<String, dynamic>> importFromFolder() async {
    final result = await _channel.invokeMapMethod<String, dynamic>(
      'devBoxImportFromFolder',
    );
    return result ?? <String, dynamic>{};
  }

  /// Stores an SDK token pasted locally in the app.
  Future<Map<String, dynamic>> setSdkToken(String token) async {
    final result = await _channel.invokeMapMethod<String, dynamic>(
      'devBoxSetSdkToken',
      <String, dynamic>{'token': token},
    );
    return result ?? <String, dynamic>{};
  }

  Future<Map<String, dynamic>> clearState() async {
    final result = await _channel.invokeMapMethod<String, dynamic>(
      'devBoxClearState',
    );
    return result ?? <String, dynamic>{};
  }
}
