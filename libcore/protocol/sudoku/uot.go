package sudoku

import (
	"encoding/binary"
	"fmt"
	"io"
	"net"
	"net/netip"
	"strconv"
	"sync"
	"syscall"
	"time"

	M "github.com/sagernet/sing/common/metadata"
)

// Target addresses use SOCKS5 address encoding: a type byte
// (1=IPv4, 3=domain, 4=IPv6), the address, then a big-endian port.
func encodeSocksaddr(destination M.Socksaddr) ([]byte, error) {
	var buf []byte
	switch {
	case destination.Fqdn != "":
		if len(destination.Fqdn) > 255 {
			return nil, fmt.Errorf("sudoku: domain too long")
		}
		buf = append(buf, 0x03, byte(len(destination.Fqdn)))
		buf = append(buf, destination.Fqdn...)
	case destination.Addr.Is4() || destination.Addr.Is4In6():
		addr := destination.Addr.Unmap().As4()
		buf = append(buf, 0x01)
		buf = append(buf, addr[:]...)
	case destination.Addr.Is6():
		addr := destination.Addr.As16()
		buf = append(buf, 0x04)
		buf = append(buf, addr[:]...)
	default:
		return nil, fmt.Errorf("sudoku: invalid destination: %s", destination.String())
	}
	buf = binary.BigEndian.AppendUint16(buf, destination.Port)
	return buf, nil
}

func decodeSocksaddr(buf []byte) (M.Socksaddr, error) {
	if len(buf) < 1 {
		return M.Socksaddr{}, fmt.Errorf("sudoku: empty address")
	}
	switch buf[0] {
	case 0x01:
		if len(buf) != 1+4+2 {
			return M.Socksaddr{}, fmt.Errorf("sudoku: bad ipv4 address length: %d", len(buf))
		}
		return M.Socksaddr{
			Addr: netip.AddrFrom4([4]byte(buf[1:5])),
			Port: binary.BigEndian.Uint16(buf[5:]),
		}, nil
	case 0x04:
		if len(buf) != 1+16+2 {
			return M.Socksaddr{}, fmt.Errorf("sudoku: bad ipv6 address length: %d", len(buf))
		}
		return M.Socksaddr{
			Addr: netip.AddrFrom16([16]byte(buf[1:17])),
			Port: binary.BigEndian.Uint16(buf[17:]),
		}, nil
	case 0x03:
		if len(buf) < 2 || len(buf) != 2+int(buf[1])+2 {
			return M.Socksaddr{}, fmt.Errorf("sudoku: bad domain address length: %d", len(buf))
		}
		return M.Socksaddr{
			Fqdn: string(buf[2 : 2+int(buf[1])]),
			Port: binary.BigEndian.Uint16(buf[2+int(buf[1]):]),
		}, nil
	default:
		return M.Socksaddr{}, fmt.Errorf("sudoku: unknown address type: %d", buf[0])
	}
}

// UoT framing: UDP datagrams ride the TCP session as
// uint16 address length || uint16 payload length || address ||
// payload, after a KIP StartUoT message. The length fields are
// uint16, so the payload cap is 65535: 65536 would truncate to 0.
const maxUoTPayload = 65535

type uotPacketConn struct {
	conn    net.Conn
	writeMu sync.Mutex
}

func (c *uotPacketConn) WriteTo(p []byte, addr net.Addr) (int, error) {
	if addr == nil {
		return 0, fmt.Errorf("sudoku: uot address is nil")
	}
	destination, err := socksaddrFromNetAddr(addr)
	if err != nil {
		return 0, err
	}
	addrBuf, err := encodeSocksaddr(destination)
	if err != nil {
		return 0, err
	}
	if len(p) > maxUoTPayload {
		// Wrap EMSGSIZE so packet relays drop this packet
		// instead of tearing down the association.
		return 0, fmt.Errorf("sudoku: uot payload too large: %d: %w", len(p), syscall.EMSGSIZE)
	}
	frame := make([]byte, 0, 4+len(addrBuf)+len(p))
	frame = binary.BigEndian.AppendUint16(frame, uint16(len(addrBuf)))
	frame = binary.BigEndian.AppendUint16(frame, uint16(len(p)))
	frame = append(frame, addrBuf...)
	frame = append(frame, p...)
	c.writeMu.Lock()
	defer c.writeMu.Unlock()
	if err := writeAll(c.conn, frame); err != nil {
		return 0, err
	}
	return len(p), nil
}

func (c *uotPacketConn) ReadFrom(p []byte) (int, net.Addr, error) {
	for {
		var header [4]byte
		if _, err := io.ReadFull(c.conn, header[:]); err != nil {
			return 0, nil, err
		}
		addrLen := int(binary.BigEndian.Uint16(header[:2]))
		payloadLen := int(binary.BigEndian.Uint16(header[2:]))
		if addrLen <= 0 || addrLen > maxUoTPayload {
			return 0, nil, fmt.Errorf("sudoku: uot invalid address length: %d", addrLen)
		}
		addrBuf := make([]byte, addrLen)
		if _, err := io.ReadFull(c.conn, addrBuf); err != nil {
			return 0, nil, err
		}
		source, err := decodeSocksaddr(addrBuf)
		if err != nil {
			if discardErr := discard(c.conn, payloadLen); discardErr != nil {
				return 0, nil, discardErr
			}
			continue
		}
		// A datagram larger than the caller's buffer is truncated
		// like a real UDP socket: hand back what fits and discard
		// the rest of this frame. Returning an error here would
		// tear down the whole UDP association over one big reply.
		n := min(payloadLen, len(p))
		if _, err := io.ReadFull(c.conn, p[:n]); err != nil {
			return 0, nil, err
		}
		if payloadLen > n {
			if err := discard(c.conn, payloadLen-n); err != nil {
				return 0, nil, err
			}
		}
		return n, netAddrFromSocksaddr(source), nil
	}
}

func discard(r io.Reader, n int) error {
	if n <= 0 {
		return nil
	}
	_, err := io.CopyN(io.Discard, r, int64(n))
	return err
}

func (c *uotPacketConn) Close() error                       { return c.conn.Close() }
func (c *uotPacketConn) LocalAddr() net.Addr                { return c.conn.LocalAddr() }
func (c *uotPacketConn) SetDeadline(t time.Time) error      { return c.conn.SetDeadline(t) }
func (c *uotPacketConn) SetReadDeadline(t time.Time) error  { return c.conn.SetReadDeadline(t) }
func (c *uotPacketConn) SetWriteDeadline(t time.Time) error { return c.conn.SetWriteDeadline(t) }

// domainAddr carries a domain destination through net.Addr.
type domainAddr struct{ hostPort string }

func (a domainAddr) Network() string { return "udp" }
func (a domainAddr) String() string  { return a.hostPort }

func netAddrFromSocksaddr(addr M.Socksaddr) net.Addr {
	if addr.Fqdn != "" {
		return domainAddr{hostPort: net.JoinHostPort(addr.Fqdn, strconv.Itoa(int(addr.Port)))}
	}
	return net.UDPAddrFromAddrPort(netip.AddrPortFrom(addr.Addr.Unmap(), addr.Port))
}

func socksaddrFromNetAddr(addr net.Addr) (M.Socksaddr, error) {
	if udpAddr, ok := addr.(*net.UDPAddr); ok {
		ip, ok := netip.AddrFromSlice(udpAddr.IP)
		if !ok {
			return M.Socksaddr{}, fmt.Errorf("sudoku: invalid udp address: %s", addr.String())
		}
		return M.Socksaddr{Addr: ip.Unmap(), Port: uint16(udpAddr.Port)}, nil
	}
	host, portText, err := net.SplitHostPort(addr.String())
	if err != nil {
		return M.Socksaddr{}, err
	}
	port, err := strconv.ParseUint(portText, 10, 16)
	if err != nil {
		return M.Socksaddr{}, err
	}
	if ip, err := netip.ParseAddr(host); err == nil {
		return M.Socksaddr{Addr: ip.Unmap(), Port: uint16(port)}, nil
	}
	return M.Socksaddr{Fqdn: host, Port: uint16(port)}, nil
}

// boundPacketConn adapts a packet connection bound to one
// destination into a net.Conn for DialContext(udp).
type boundPacketConn struct {
	packet      net.PacketConn
	destination net.Addr
}

func (c *boundPacketConn) Read(p []byte) (int, error) {
	n, _, err := c.packet.ReadFrom(p)
	return n, err
}

func (c *boundPacketConn) Write(p []byte) (int, error) {
	return c.packet.WriteTo(p, c.destination)
}

func (c *boundPacketConn) Close() error                       { return c.packet.Close() }
func (c *boundPacketConn) LocalAddr() net.Addr                { return c.packet.LocalAddr() }
func (c *boundPacketConn) RemoteAddr() net.Addr               { return c.destination }
func (c *boundPacketConn) SetDeadline(t time.Time) error      { return c.packet.SetDeadline(t) }
func (c *boundPacketConn) SetReadDeadline(t time.Time) error  { return c.packet.SetReadDeadline(t) }
func (c *boundPacketConn) SetWriteDeadline(t time.Time) error { return c.packet.SetWriteDeadline(t) }
