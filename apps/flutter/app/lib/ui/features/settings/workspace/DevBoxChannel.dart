// ignore_for_file: file_names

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
}
