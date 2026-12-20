package light.rift.aidl;

import light.rift.aidl.SpeedDisplayData;
import light.rift.aidl.TrafficData;

oneway interface IRiftAppServiceCallback {
  void stateChanged(int state, String profileName, String msg);
  void cbSpeedUpdate(in SpeedDisplayData stats);
  void cbTrafficUpdate(in TrafficData stats);
  void cbSelectorUpdate(long id);
  // Auto speed test (step ②, 2026-11-25): per-node progress. state: 1 testing / 2 queued / 0 done (clear);
  // profileId = -1 means the whole round finished.
  void cbTestProgress(long profileId, int state);
  // 243：网络质量测速结果。成功时 resultJson 非空、error 为空；
  // 失败/取消/重复发起时 error 非空。两者恰有其一。
  void cbNetworkQualityResult(int requestId, String resultJson, String error);
  // 244：测速实时进度。phase 0 空闲探针 / 1 下载 / 2 上传 / 3 完成，
  // capacityBps 为当前方向实时容量（测速流量不进 Clash 统计，
  // 表盘靠这个动）。
  void cbNetworkQualityProgress(int requestId, int phase, long capacityBps, int rpm, long elapsedMs);
}
