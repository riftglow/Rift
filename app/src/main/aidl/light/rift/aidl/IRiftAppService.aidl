package light.rift.aidl;

import light.rift.aidl.IRiftAppServiceCallback;

interface IRiftAppService {
  int getState();
  String getProfileName();

  void registerCallback(in IRiftAppServiceCallback cb, int id);
  oneway void unregisterCallback(in IRiftAppServiceCallback cb);

  int urlTest();

  String routeMatch(String target, int port);

  String networkQualityTest(String outboundTag, String configURL, boolean serial, int maxRuntimeSeconds, boolean useHTTP3);

  String stunNATTest(String server);
}
