package libcore

// 审核 #8/#27 嫁接断言：注册表是手工枚举（box_include.go），
// 上游新类型不会自动出现、漏注册（如 188 的 MASQUE）要到节点
// 进配置才整份启动失败；VLESS 注册顺序覆盖官方实现，顺序
// 漂移会让 XHTTP 静默失效；复制的 VLESS outbound options
// 漏跟上游新字段时 json 静默丢弃。以下断言把三者钉死：
// 集合变化必须是有意为之并同步改这里与升核心清单。

import (
	"reflect"
	"slices"
	"strings"
	"testing"

	"github.com/sagernet/sing-box/option"

	customVless "libcore/protocol/vless"
)

func assertTypes(t *testing.T, name string, got []string, want []string) {
	t.Helper()
	slices.Sort(want)
	if !slices.Equal(got, want) {
		t.Fatalf("%s 注册集合漂移:\n got %v\nwant %v\n（有意增删请同步本断言与 patches/README 升核心清单）", name, got, want)
	}
}

func TestRegistryTypeSets(t *testing.T) {
	assertTypes(t, "inbound", riftAndroidInboundRegistry().OptionTypes(), []string{
		"tun", "redirect", "tproxy", "direct", "socks", "http", "mixed",
	})
	assertTypes(t, "outbound", riftAndroidOutboundRegistry().OptionTypes(), []string{
		"direct", "block", "dns", "selector", "urltest",
		"socks", "http", "shadowsocks", "vmess", "trojan", "tor", "ssh",
		"shadowtls", "vless", "anytls", "hysteria", "tuic", "hysteria2",
		"snell", "naive", "sudoku", "wireguard", // wireguard 为废弃 stub，明确报错；sudoku 为 libcore 嫁接
	})
	assertTypes(t, "endpoint", riftAndroidEndpointRegistry().OptionTypes(), []string{
		"wireguard", "masque-client", "masque-server",
	})
	assertTypes(t, "dns transport", riftAndroidDNSTransportRegistry(nil).OptionTypes(), []string{
		"tcp", "udp", "tls", "https", "hosts", "fakeip", "quic", "h3", "local",
	})
	assertTypes(t, "service", riftAndroidServiceRegistry().OptionTypes(), nil)
	assertTypes(t, "certificate provider", riftAndroidCertificateProviderRegistry().OptionTypes(), nil)
}

// VLESS 必须由 Rift 的 graft 实现覆盖官方：CreateOptions 返回
// 的是 libcore 的 options 类型（带 XHTTP transport），不是
// 上游 option.VLESSOutboundOptions。注册顺序漂移时此断言红。
func TestVLESSRegisteredByGraft(t *testing.T) {
	options, loaded := riftAndroidOutboundRegistry().CreateOptions("vless")
	if !loaded {
		t.Fatal("vless 未注册")
	}
	if _, isGraft := options.(*customVless.VLESSOutboundOptions); !isGraft {
		t.Fatalf("vless 注册被官方实现覆盖，XHTTP graft 失效: %T", options)
	}
}

// jsonFieldNames 收集结构体（含嵌入）全部 json 字段名。
func jsonFieldNames(t reflect.Type, seen map[reflect.Type]bool) map[string]bool {
	fields := make(map[string]bool)
	if t.Kind() == reflect.Pointer {
		t = t.Elem()
	}
	if t.Kind() != reflect.Struct || seen[t] {
		return fields
	}
	seen[t] = true
	for i := 0; i < t.NumField(); i++ {
		field := t.Field(i)
		if field.Anonymous {
			for name := range jsonFieldNames(field.Type, seen) {
				fields[name] = true
			}
			continue
		}
		tag := field.Tag.Get("json")
		if tag == "" || tag == "-" {
			continue
		}
		fields[strings.Split(tag, ",")[0]] = true
	}
	return fields
}

// 复制的 VLESS options 与上游字段集必须一致：上游加新 option
// 而 graft 没跟时，这里红，而不是配置里写了被 json 静默丢弃。
func TestVLESSOptionsFieldParity(t *testing.T) {
	graft := jsonFieldNames(reflect.TypeOf(customVless.VLESSOutboundOptions{}), make(map[reflect.Type]bool))
	upstream := jsonFieldNames(reflect.TypeOf(option.VLESSOutboundOptions{}), make(map[reflect.Type]bool))
	for name := range upstream {
		if !graft[name] {
			t.Errorf("上游 VLESS option %q 未进 graft options，会被 json 静默丢弃", name)
		}
	}
	for name := range graft {
		if !upstream[name] {
			t.Errorf("graft VLESS option %q 上游不存在（已删或改名？）", name)
		}
	}
}
