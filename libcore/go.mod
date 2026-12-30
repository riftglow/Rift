module libcore

go 1.26.11

require (
	github.com/gofrs/uuid/v5 v5.5.1 // indirect
	github.com/metacubex/utls v1.9.0-alpha.1
	github.com/miekg/dns v1.1.72
	github.com/sagernet/quic-go v0.66.0-sing-box-mod.1.0.20261224143104-80da2e178c54
	github.com/sagernet/sing v0.9.7-0.20261228055619-d56611d3a94d
	// 版本唯一来源是 ../rift.properties 的 SINGBOX_VERSION；此处仅为 Go
	// module graph 所需占位值，实际源码始终由下方 replace 指向 CI 检出的官方 tag。
	github.com/sagernet/sing-box v0.0.0
	github.com/sagernet/sing-quic v0.7.2-0.20261228055929-c0505a53b223
	github.com/sagernet/sing-tun v0.9.7-0.20261228091243-a487cbded42e
	github.com/sagernet/sing-vmess v0.2.9-0.20261223024356-cfd88b812f47
	github.com/ulikunitz/xz v0.5.15
	golang.org/x/crypto v0.59.0
	golang.org/x/mobile v0.0.0-20231108233038-35478a0c49da
	golang.org/x/net v0.63.0
	golang.org/x/sys v0.50.0
)

require (
	github.com/ajg/form v1.5.1 // indirect
	github.com/andybalholm/brotli v1.1.0 // indirect
	github.com/caddyserver/certmagic v0.25.3-0.20260421143802-60d9d8b415d6 // indirect
	github.com/caddyserver/zerossl v0.1.5 // indirect
	github.com/cretz/bine v0.2.0 // indirect
	github.com/database64128/netx-go v0.1.1 // indirect
	github.com/database64128/tfo-go/v2 v2.4.2 // indirect
	github.com/ebitengine/purego v0.11.3 // indirect
	github.com/florianl/go-nfqueue/v2 v2.1.0 // indirect
	github.com/fsnotify/fsnotify v1.10.1 // indirect
	github.com/gaissmai/bart v0.29.0 // indirect
	github.com/go-chi/chi/v5 v5.2.5 // indirect
	github.com/go-chi/render v1.0.3 // indirect
	github.com/go-ole/go-ole v1.3.0 // indirect
	github.com/gobwas/httphead v0.1.0 // indirect
	github.com/gobwas/pool v0.2.1 // indirect
	github.com/godbus/dbus/v5 v5.2.2 // indirect
	github.com/google/btree v1.1.3 // indirect
	github.com/google/go-cmp v0.7.0 // indirect
	github.com/hashicorp/yamux v0.1.2 // indirect
	github.com/jsimonetti/rtnetlink v1.4.2 // indirect
	github.com/klauspost/compress v1.20.2 // indirect
	github.com/klauspost/cpuid/v2 v2.3.0 // indirect
	github.com/libdns/acmedns v0.5.0 // indirect
	github.com/libdns/alidns v1.0.6 // indirect
	github.com/libdns/cloudflare v0.2.2 // indirect
	github.com/libdns/libdns v1.1.1 // indirect
	github.com/logrusorgru/aurora v2.0.3+incompatible // indirect
	github.com/mdlayher/netlink v1.11.2 // indirect
	github.com/mdlayher/socket v0.7.0 // indirect
	github.com/mholt/acmez/v3 v3.1.6 // indirect
	github.com/quic-go/qpack v0.6.0 // indirect
	github.com/sagernet/bbolt v0.0.0-20261124060517-2ab7bd6d2bff // indirect
	github.com/sagernet/cors v1.2.1 // indirect
	github.com/sagernet/cronet-go v0.0.0-20261219121230-29b0a1b87e3e // indirect
	github.com/sagernet/cronet-go/all v0.0.0-20261219121230-29b0a1b87e3e // indirect
	github.com/sagernet/cronet-go/lib/android_386 v0.0.0-20261219120536-6931229edef8 // indirect
	github.com/sagernet/cronet-go/lib/android_amd64 v0.0.0-20261219120536-6931229edef8 // indirect
	github.com/sagernet/cronet-go/lib/android_arm v0.0.0-20261219120536-6931229edef8 // indirect
	github.com/sagernet/cronet-go/lib/android_arm64 v0.0.0-20261219120536-6931229edef8 // indirect
	github.com/sagernet/cronet-go/lib/darwin_amd64 v0.0.0-20261219120536-6931229edef8 // indirect
	github.com/sagernet/cronet-go/lib/darwin_arm64 v0.0.0-20261219120536-6931229edef8 // indirect
	github.com/sagernet/cronet-go/lib/ios_amd64_simulator v0.0.0-20261219120536-6931229edef8 // indirect
	github.com/sagernet/cronet-go/lib/ios_arm64 v0.0.0-20261219120536-6931229edef8 // indirect
	github.com/sagernet/cronet-go/lib/ios_arm64_simulator v0.0.0-20261219120536-6931229edef8 // indirect
	github.com/sagernet/cronet-go/lib/linux_386 v0.0.0-20261219120536-6931229edef8 // indirect
	github.com/sagernet/cronet-go/lib/linux_386_musl v0.0.0-20261219120536-6931229edef8 // indirect
	github.com/sagernet/cronet-go/lib/linux_amd64 v0.0.0-20261219120536-6931229edef8 // indirect
	github.com/sagernet/cronet-go/lib/linux_amd64_musl v0.0.0-20261219120536-6931229edef8 // indirect
	github.com/sagernet/cronet-go/lib/linux_arm v0.0.0-20261219120536-6931229edef8 // indirect
	github.com/sagernet/cronet-go/lib/linux_arm64 v0.0.0-20261219120536-6931229edef8 // indirect
	github.com/sagernet/cronet-go/lib/linux_arm64_musl v0.0.0-20261219120536-6931229edef8 // indirect
	github.com/sagernet/cronet-go/lib/linux_arm_musl v0.0.0-20261219120536-6931229edef8 // indirect
	github.com/sagernet/cronet-go/lib/linux_loong64 v0.0.0-20261219120536-6931229edef8 // indirect
	github.com/sagernet/cronet-go/lib/linux_loong64_musl v0.0.0-20261219120536-6931229edef8 // indirect
	github.com/sagernet/cronet-go/lib/linux_mips64le v0.0.0-20261219120536-6931229edef8 // indirect
	github.com/sagernet/cronet-go/lib/linux_mipsle v0.0.0-20261219120536-6931229edef8 // indirect
	github.com/sagernet/cronet-go/lib/linux_mipsle_musl v0.0.0-20261219120536-6931229edef8 // indirect
	github.com/sagernet/cronet-go/lib/linux_riscv64 v0.0.0-20261219120536-6931229edef8 // indirect
	github.com/sagernet/cronet-go/lib/linux_riscv64_musl v0.0.0-20261219120536-6931229edef8 // indirect
	github.com/sagernet/cronet-go/lib/tvos_amd64_simulator v0.0.0-20261219120536-6931229edef8 // indirect
	github.com/sagernet/cronet-go/lib/tvos_arm64 v0.0.0-20261219120536-6931229edef8 // indirect
	github.com/sagernet/cronet-go/lib/tvos_arm64_simulator v0.0.0-20261219120536-6931229edef8 // indirect
	github.com/sagernet/cronet-go/lib/windows_amd64 v0.0.0-20261219120536-6931229edef8 // indirect
	github.com/sagernet/cronet-go/lib/windows_arm64 v0.0.0-20261219120536-6931229edef8 // indirect
	github.com/sagernet/fswatch v0.1.3-0.20261206004412-0f3da2cc8c36 // indirect
	github.com/sagernet/gvisor v0.0.0-20260727.0-sing-box-mod.1 // indirect
	github.com/sagernet/netlink v0.0.0-20261125120807-b006b90aa077 // indirect
	github.com/sagernet/nftables v0.3.0-mod.4.0.20261114074246-0b310c3e010b // indirect
	github.com/sagernet/sing-anytls v0.0.0-20261130041010-3d7db6ab4eb1 // indirect
	github.com/sagernet/sing-mux v0.3.10-0.20261223024355-29cb9368ad34 // indirect
	github.com/sagernet/sing-shadowsocks v0.2.9-0.20261222105445-c2a6315dad87 // indirect
	github.com/sagernet/sing-shadowsocks2 v0.2.2-0.20261222105445-5a07ac6276e6 // indirect
	github.com/sagernet/sing-shadowtls v0.2.2-0.20261130041900-48a23e99c5db // indirect
	github.com/sagernet/sing-snell v0.0.0-20261222102955-6be4ed9421fb // indirect
	github.com/sagernet/sing-tailscale v0.0.0-20261228112447-612e413d9fa9 // indirect
	github.com/sagernet/sing-usbip v0.0.0-20261221003954-546702904739 // indirect
	github.com/sagernet/sing-wireguard v0.0.0-20261228091408-f65efc98dbd8 // indirect
	github.com/sagernet/smux v1.5.50-sing-box-mod.1 // indirect
	github.com/sagernet/ws v0.0.0-20231204124109-acfe8907c854 // indirect
	github.com/vishvananda/netns v0.0.5 // indirect
	github.com/zeebo/blake3 v0.2.4 // indirect
	go.uber.org/multierr v1.11.0 // indirect
	go.uber.org/zap v1.27.1 // indirect
	go.uber.org/zap/exp v0.3.0 // indirect
	go4.org/netipx v0.0.0-20260823151212-3075585bcbeb // indirect
	golang.org/x/exp v0.0.0-20261124000051-d6646c509b6d // indirect
	golang.org/x/mod v0.43.0 // indirect
	golang.org/x/sync v0.25.0 // indirect
	golang.org/x/text v0.44.0 // indirect
	golang.org/x/time v0.16.0 // indirect
	golang.org/x/tools v0.53.0 // indirect
	golang.zx2c4.com/wireguard/windows v1.0.1 // indirect
	google.golang.org/genproto/googleapis/rpc v0.0.0-20260817212433-ac3dfec99bb1 // indirect
	google.golang.org/grpc v1.85.0 // indirect
	google.golang.org/protobuf v1.36.12 // indirect
	lukechampine.com/blake3 v1.3.0 // indirect
)

// 官方内核：构建时由 buildScript/lib/core/get_source.sh 按 rift.properties 的
// SINGBOX_VERSION 克隆并校验 SagerNet/sing-box 到仓库同级目录（../../sing-box）。
replace github.com/sagernet/sing-box => ../../sing-box
