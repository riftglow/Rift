//go:build !android

package libcore

func extractAssets() {}

// ensureYacd 在 Android 上保证仪表板文件就位（assets_android.go）；
// 非 Android（桌面 go test）无打包资产，no-op。审核 #26：此前
// 缺这个 stub，libcore 测试在非 Android 上根本编不过。
func ensureYacd() {}
