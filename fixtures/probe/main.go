// SPDX-License-Identifier: Apache-2.0
// The program the tests run in the box.
package main

import (
	"bufio"
	"fmt"
	"io"
	"net"
	"os"
	"strconv"
	"strings"
	"time"
)

func main() {
	check := func(err error) {
		if err != nil {
			fmt.Fprintln(os.Stderr, err)
			os.Exit(1)
		}
	}
	switch os.Args[1] {
	case "hello":
		fmt.Println("hello from", os.Getenv("WHO"))
	case "exit":
		n, _ := strconv.Atoi(os.Args[2])
		fmt.Fprintln(os.Stderr, "leaving")
		os.Exit(n)
	case "upper": // answers line by line
		s := bufio.NewScanner(os.Stdin)
		for s.Scan() {
			fmt.Println(strings.ToUpper(s.Text()))
		}
	case "count": // how much input came
		n, err := io.Copy(io.Discard, os.Stdin)
		check(err)
		fmt.Println(n)
	case "put":
		check(os.MkdirAll("/data/sub", 0o755))
		check(os.WriteFile("/data/sub/kept.tmp", []byte(os.Args[2]), 0o600))
		check(os.Rename("/data/sub/kept.tmp", "/data/sub/kept"))
		check(os.WriteFile("/data/passing", []byte("x"), 0o600))
	case "get":
		b, err := os.ReadFile("/data/sub/kept")
		check(err)
		fmt.Println(string(b))
	case "dial":
		c, err := net.DialTimeout("tcp", os.Args[2], 10*time.Second)
		check(err)
		fmt.Fprintln(c, "ping")
		line, err := bufio.NewReader(c).ReadString('\n')
		check(err)
		fmt.Print(line)
	case "tick": // a line every 200 ms with the time since the last one, so a pause shows
		last := time.Now()
		for k := 0; ; k++ {
			time.Sleep(200 * time.Millisecond)
			now := time.Now()
			fmt.Println(k, now.Sub(last).Milliseconds(), now.UnixMilli())
			last = now
		}
	case "spin": // the same without ever waiting
		last := time.Now()
		for k := 0; ; k++ {
			for time.Since(last) < 200*time.Millisecond {
			}
			now := time.Now()
			fmt.Println(k, now.Sub(last).Milliseconds(), now.UnixMilli())
			last = now
		}
	case "stream": // reads lines from a server until it ends, and says when and how it did
		c, err := net.DialTimeout("tcp", os.Args[2], 10*time.Second)
		check(err)
		fmt.Fprintln(c, "ping")
		r := bufio.NewReader(c)
		for {
			line, err := r.ReadString('\n')
			if err != nil {
				fmt.Println("ended:", err)
				return
			}
			fmt.Print(line)
		}
	case "use": // takes and touches this many MiB, then waits
		n, _ := strconv.Atoi(os.Args[2])
		b := make([]byte, n<<20)
		for k := range b {
			b[k] = byte(k)
		}
		fmt.Println("holding", len(b)>>20)
		time.Sleep(time.Hour)
	case "wait":
		time.Sleep(time.Hour)
	}
}
