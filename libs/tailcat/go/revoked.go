package main

import (
	"bufio"
	"io"
	"net"
	"net/http"
	"strconv"
	"time"
)

const (
	revokedMessage = "This device was unpaired"
	maxRequest     = 16 << 10
)

// A revoked phone receives the same HTTP refusal as a revoked Device, without reaching the Server.
func answerRevoked(c net.Conn) {
	c.SetDeadline(time.Now().Add(5 * time.Second))
	if _, err := http.ReadRequest(bufio.NewReader(io.LimitReader(c, maxRequest))); err != nil {
		return
	}
	body := `{"code":"unauthenticated","message":"` + revokedMessage + `"}`
	io.WriteString(c, "HTTP/1.1 401 Unauthorized\r\nContent-Type: application/json\r\nContent-Length: "+strconv.Itoa(len(body))+"\r\nConnection: close\r\n\r\n"+body)
}
