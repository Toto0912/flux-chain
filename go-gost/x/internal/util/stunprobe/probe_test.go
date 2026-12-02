package stunprobe

import (
	"bytes"
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/binary"
	"net"
	"testing"
	"time"
)

func TestBindingReplyRequiresMatchingTransactionAndMappedAddress(t *testing.T) {
	request := make([]byte, stunHeaderLen)
	copy(request[8:], "transaction1")
	reply := make([]byte, stunHeaderLen+12)
	copy(reply, request)
	binary.BigEndian.PutUint16(reply, bindingOK)
	binary.BigEndian.PutUint16(reply[2:], 12)
	binary.BigEndian.PutUint32(reply[4:], magicCookie)
	binary.BigEndian.PutUint16(reply[20:], 0x0020)
	binary.BigEndian.PutUint16(reply[22:], 8)
	reply[25] = 1
	if !validBindingReply(reply, request) {
		t.Fatal("valid Binding response rejected")
	}
	wrongID := bytes.Clone(reply)
	wrongID[8] ^= 1
	if validBindingReply(wrongID, request) || validBindingReply(reply[:len(reply)-1], request) {
		t.Fatal("mismatched or truncated Binding response accepted")
	}
	reply[21] = 0x21
	if validBindingReply(reply, request) {
		t.Fatal("accepted a response without XOR-MAPPED-ADDRESS")
	}
}

func TestProbeDoesNotAcceptUdpEchoAsSuccessfulStun(t *testing.T) {
	listener, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer listener.Close()
	key := bytes.Repeat([]byte{1}, 32)
	go func() {
		packet := make([]byte, signedLen)
		n, peer, err := listener.ReadFrom(packet)
		if err == nil {
			listener.WriteTo(packet[:n], peer)
		}
	}()
	ctx, cancel := context.WithTimeout(context.Background(), 100*time.Millisecond)
	defer cancel()
	if elapsed, err := Probe(ctx, listener.LocalAddr().String(), key); err == nil {
		t.Fatalf("ordinary UDP echo was counted as a STUN response (%s)", elapsed)
	}
}

func TestExpiredOrUnsignedRelayDatagramsAreIgnored(t *testing.T) {
	packet := make([]byte, signedLen)
	binary.BigEndian.PutUint16(packet, binding)
	binary.BigEndian.PutUint32(packet[4:], magicCookie)
	binary.BigEndian.PutUint64(packet[stunHeaderLen:], uint64(time.Now().Unix()-120))
	key := bytes.Repeat([]byte{1}, 32)
	sign(packet, key)
	if reply, err := Relay(context.Background(), "invalid", "", packet, key, nil); reply != nil || err != nil {
		t.Fatal("expired packet reached the next hop dialer")
	}
	binary.BigEndian.PutUint64(packet[stunHeaderLen:], uint64(time.Now().Unix()))
	if reply, err := Relay(context.Background(), "invalid", "", packet, key, nil); reply != nil || err != nil {
		t.Fatal("unsigned packet reached the next hop dialer")
	}
}

func TestProbeFixedEchoRequiresSignedFCR2Reply(t *testing.T) {
	key := bytes.Repeat([]byte{0x42}, sha256.Size)
	wrongKey := bytes.Repeat([]byte{0x99}, sha256.Size)

	listener, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer listener.Close()

	go func() {
		buf := make([]byte, 128)
		for {
			n, peer, err := listener.ReadFrom(buf)
			if err != nil {
				return
			}
			if n == echoPacketLen && string(buf[:4]) == echoRequestMagic {
				reply := make([]byte, echoPacketLen)
				copy(reply[:4], echoReplyMagic)
				copy(reply[4:echoHeaderLen], buf[4:echoHeaderLen])
				mac := hmac.New(sha256.New, key)
				mac.Write(reply[:echoHeaderLen])
				copy(reply[echoHeaderLen:], mac.Sum(nil))
				_, _ = listener.WriteTo(reply, peer)
			}
		}
	}()

	dialer := net.Dialer{}
	dial := func(ctx context.Context, addr string) (net.Conn, error) {
		return dialer.DialContext(ctx, "udp4", addr)
	}

	ctx, cancel := context.WithTimeout(context.Background(), time.Second)
	defer cancel()
	rtt, err := ProbeFixedEcho(ctx, listener.LocalAddr().String(), key, dial)
	if err != nil || rtt < 0 {
		t.Fatalf("expected ProbeFixedEcho success, got rtt=%s err=%v", rtt, err)
	}

	shortCtx, shortCancel := context.WithTimeout(context.Background(), 100*time.Millisecond)
	defer shortCancel()
	if _, err := ProbeFixedEcho(shortCtx, listener.LocalAddr().String(), wrongKey, dial); err == nil {
		t.Fatal("expected ProbeFixedEcho with wrong key to fail")
	}
	if _, err := ProbeFixedEcho(shortCtx, listener.LocalAddr().String(), []byte("short"), dial); err == nil {
		t.Fatal("expected ProbeFixedEcho with invalid key length to fail")
	}
}

func startSignedEchoServer(t *testing.T, key []byte) string {
	t.Helper()
	listener, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = listener.Close() })
	go func() {
		buf := make([]byte, 128)
		for {
			n, peer, err := listener.ReadFrom(buf)
			if err != nil {
				return
			}
			if n == echoPacketLen && string(buf[:4]) == echoRequestMagic {
				mac := hmac.New(sha256.New, key)
				mac.Write(buf[:echoHeaderLen])
				if !hmac.Equal(buf[echoHeaderLen:echoPacketLen], mac.Sum(nil)) {
					continue
				}
				reply := make([]byte, echoPacketLen)
				copy(reply[:4], echoReplyMagic)
				copy(reply[4:echoHeaderLen], buf[4:echoHeaderLen])
				replyMac := hmac.New(sha256.New, key)
				replyMac.Write(reply[:echoHeaderLen])
				copy(reply[echoHeaderLen:], replyMac.Sum(nil))
				_, _ = listener.WriteTo(reply, peer)
			}
		}
	}()
	return listener.LocalAddr().String()
}

func TestRelayTargetsSelectsEchoTargetByIndexAndValidatesBounds(t *testing.T) {
	stunKey := bytes.Repeat([]byte{0x11}, sha256.Size)
	echoKey := bytes.Repeat([]byte{0x22}, sha256.Size)
	target0 := startSignedEchoServer(t, echoKey)
	target1 := startSignedEchoServer(t, echoKey)
	targets := []string{target0, target1}

	for _, idx := range []int{0, 1} {
		request := make([]byte, signedLen)
		if err := fillBindingRequest(request); err != nil {
			t.Fatal(err)
		}
		request[8] = byte(idx)
		binary.BigEndian.PutUint64(request[stunHeaderLen:], uint64(time.Now().Unix()))
		sign(request, stunKey)
		ctx, cancel := context.WithTimeout(context.Background(), time.Second)
		reply, err := RelayTargets(ctx, "", targets, "", request, stunKey, echoKey)
		cancel()
		if err != nil {
			t.Fatalf("expected index %d to succeed, got %v", idx, err)
		}
		if !validSigned(reply, stunKey, bindingOK) || !sameTransaction(reply, request) {
			t.Fatalf("invalid signed reply for index %d", idx)
		}
	}

	outOfRange := make([]byte, signedLen)
	if err := fillBindingRequest(outOfRange); err != nil {
		t.Fatal(err)
	}
	outOfRange[8] = 2
	binary.BigEndian.PutUint64(outOfRange[stunHeaderLen:], uint64(time.Now().Unix()))
	sign(outOfRange, stunKey)
	ctx, cancel := context.WithTimeout(context.Background(), time.Second)
	defer cancel()
	if _, err := RelayTargets(ctx, "", targets, "", outOfRange, stunKey, echoKey); err == nil {
		t.Fatal("expected out-of-range targetIndex to fail")
	}

	legacyRandomByte := make([]byte, signedLen)
	if err := fillBindingRequest(legacyRandomByte); err != nil {
		t.Fatal(err)
	}
	legacyRandomByte[8] = 200
	binary.BigEndian.PutUint64(legacyRandomByte[stunHeaderLen:], uint64(time.Now().Unix()))
	sign(legacyRandomByte, stunKey)
	legacyCtx, legacyCancel := context.WithTimeout(context.Background(), time.Second)
	defer legacyCancel()
	if reply, err := RelayTargets(legacyCtx, "", nil, target0, legacyRandomByte, stunKey, echoKey); err != nil || !validSigned(reply, stunKey, bindingOK) {
		t.Fatalf("expected single legacy echoTarget to ignore packet[8], got err=%v", err)
	}
}
