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

  // 243：测速改异步。原同步调用在 :bg 的 Binder 线程上堵满整个测速
  // 预算（节点对测速端点不通时实测堵 26 秒），连带连接像掉线。
  // oneway 发起、结果经 cbNetworkQualityResult 回调；同一时刻只跑
  // 一个，重复发起直接回调错误。requestId 由 UI 代次号充当，结果
  // 回带，迟到结果不会被下一轮误收。
  oneway void networkQualityTest(int requestId, String outboundTag, String configURL, boolean serial, int maxRuntimeSeconds, boolean useHTTP3);

  String stunNATTest(String server);

  // 241：流量页后台 CPU/运行时长。跨进程读 /proc/<pid>/stat 被系统
  // 拦（hidepid/SELinux），改由 :bg 进程自己上报：
  // [elapsedCpuTimeMs, processUptimeMs, pid]，取不到的项为 -1；
  // pid 供 UI 识别 :bg 重启、重置 CPU 差值基线。
  long[] backendStats();

  // 243：主动停测速（UI 退出/超时）。新方法加在接口末尾，避免
  // 移位已有方法事务码（旧 :bg 残留混搭时不打错方法）。
  oneway void cancelNetworkQualityTest(int requestId);

  // 251 小部件 H5：当前实际在跑的成员节点 id。failover/balancer/
  // urltest 组核心自动切成员时 selectedProxy 不动、getProfileName
  // 的 displayProfileName 也只在 selector 切换时更新，小部件按
  // 名字对账会显示错节点；改由 :bg 按核心 active outbound tag
  // 反查 id，UI 按 id 取名/延时。取不到（未连/核心未起）为 0。
  // 同样只加在末尾；旧 :bg 无此事务码，调用方 catch 后回落 0。
  // 本接口只有 Kotlin 侧 BaseService.Binder 一个实现，libcore/Go
  // 侧无对应实现需同步（已核查）。
  long getProfileId();
}
