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

  // 241：流量页后台 CPU/运行时长。跨进程读 /proc/<pid>/stat 被系统
  // 拦（hidepid/SELinux），改由 :bg 进程自己上报：
  // [elapsedCpuTimeMs, processUptimeMs, pid]，取不到的项为 -1；
  // pid 供 UI 识别 :bg 重启、重置 CPU 差值基线。
  long[] backendStats();
}
