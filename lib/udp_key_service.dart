import 'package:flutter_secure_storage/flutter_secure_storage.dart';

class UdpKeyService {
  static const FlutterSecureStorage _storage = FlutterSecureStorage();
  static const String _key = 'udp_key';

  static Future<String?> read() => _storage.read(key: _key);

  static Future<void> write(String value) => _storage.write(key: _key, value: value);

  static Future<void> clear() => _storage.delete(key: _key);
}
