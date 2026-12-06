package light.rift.aidl;

import light.rift.aidl.IRiftAppServiceCallback;

interface IRiftAppService {
  int getState();
  String getProfileName();

  // -145：failover 成员变了，UI 进程推新的通知栏标题过来（锁屏/通知栏
  // 也显示实际在跑的成员）。oneway 异步，不阻塞 UI。
  oneway void setNotificationTitle(String title);

  void registerCallback(in IRiftAppServiceCallback cb, int id);
  oneway void unregisterCallback(in IRiftAppServiceCallback cb);

  int urlTest();

  String routeMatch(String target, int port);

  String networkQualityTest(String outboundTag, String configURL, boolean serial, int maxRuntimeSeconds, boolean useHTTP3);

  String stunNATTest(String server);
}
