package main

import (
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"log"
	"mime"
	"net"
	"net/http"
	"net/url"
	"os"
	"strconv"
	"strings"
	"time"

	"github.com/core607/kumo-runtime/web"
)

func main() {
	if len(os.Args) == 2 && os.Args[1] == "worker" {
		if err := worker(os.Stdin, os.Stdout); err != nil {
			log.Fatal(err)
		}
		return
	}
	port := flag.Int("port", 8787, "loopback port (0 for automatic)")
	data := flag.String("data", ".kumo-demo", "directory for the single local example")
	flag.Parse()
	if err := os.MkdirAll(*data, 0700); err != nil {
		log.Fatal(err)
	}
	lock, err := lockDir(*data)
	if err != nil {
		log.Fatal("cannot lock demo directory: ", err)
	}
	defer lock.Close()
	s, err := openCase(*data)
	if err != nil {
		log.Fatal(err)
	}
	ln, err := net.Listen("tcp4", fmt.Sprintf("127.0.0.1:%d", *port))
	if err != nil {
		log.Fatal(err)
	}
	srv := http.Server{
		Handler: s.handler(ln.Addr().String()), ReadTimeout: 5 * time.Second,
		WriteTimeout: 10 * time.Second, IdleTimeout: 30 * time.Second,
	}
	fmt.Println("http://" + ln.Addr().String())
	log.Fatal(srv.Serve(ln))
}

func (s *server) handler(host string) http.Handler {
	page := web.Handler()
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Cache-Control", "no-store")
		w.Header().Set("X-Content-Type-Options", "nosniff")
		w.Header().Set("Content-Security-Policy", "default-src 'self'; frame-ancestors 'none'; base-uri 'none'")
		if r.Host != host {
			http.Error(w, "Forbidden", http.StatusForbidden)
			return
		}
		if r.Method == "GET" && (r.URL.Path == "/" || r.URL.Path == "/app.css" || r.URL.Path == "/app.js") {
			page.ServeHTTP(w, r)
			return
		}
		origin := r.Header.Get("Origin")
		if (origin != "" && origin != "http://"+host) || r.Header.Get("Sec-Fetch-Site") == "cross-site" {
			http.Error(w, "Forbidden", http.StatusForbidden)
			return
		}
		status, result := s.api(w, r)
		w.Header().Set("Content-Type", "application/json; charset=utf-8")
		w.WriteHeader(status)
		json.NewEncoder(w).Encode(result)
	})
}

func problem(message string) map[string]string { return map[string]string{"error": message} }

func (s *server) api(w http.ResponseWriter, r *http.Request) (int, any) {
	var action string
	var v int
	if r.Method == "POST" {
		typ, _, err := mime.ParseMediaType(r.Header.Get("Content-Type"))
		if err != nil || typ != "application/x-www-form-urlencoded" || r.URL.RawQuery != "" {
			return 400, problem("请求格式不正确")
		}
		r.Body = http.MaxBytesReader(w, r.Body, 512)
		if r.ParseForm() != nil {
			return 400, problem("请求内容不正确")
		}
		f := r.PostForm
		if !validForm(f) {
			return 400, problem("需要一个操作和一个版本号")
		}
		action = f.Get("action")
		v, _ = strconv.Atoi(f.Get("version"))
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.failed {
		return 503, problem("保存失败，请检查数据目录并重启")
	}
	var err error
	switch {
	case r.Method == "GET" && r.URL.Path == "/api/case":
		return 200, s.current
	case r.Method == "GET" && strings.HasPrefix(r.URL.Path, "/runs/"):
		for _, run := range s.current.Runs {
			if r.URL.Path == "/runs/"+run.ID {
				return 200, run
			}
		}
	case r.Method == "POST" && r.URL.Path == "/api/review":
		next := s.current
		if err = next.review(action, v); err == nil {
			if err = s.save(next); err == nil {
				return 200, next
			}
		}
	case r.Method == "POST" && r.URL.Path == "/runs":
		var run Run
		var created bool
		run, created, err = s.submit(action, v)
		if err == nil {
			if created {
				return 202, run
			}
			return 200, run
		}
	}
	if errors.Is(err, conflict) {
		return 409, problem(conflict.Error())
	}
	if err != nil {
		return 500, problem("保存失败")
	}
	return 404, problem("未找到记录")
}

func validForm(f url.Values) bool {
	return len(f) == 2 && len(f["action"]) == 1 && len(f["version"]) == 1 &&
		len(f.Get("version")) == 1 && strings.Contains("012", f.Get("version"))
}
