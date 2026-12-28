package main

import (
	"bytes"
	"encoding/json"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestHandoffPayload(t *testing.T) {
	c := Case{Version: 2, Approved: 2, Feedback: "private feedback", Drafts: []Draft{{1, "private v1"}, {2, "approved"}}, Runs: []Run{{Instruction: "private question"}}}
	in, err := c.input("design", 2)
	if err != nil {
		t.Fatal(err)
	}
	wire, _ := json.Marshal(in)
	if string(wire) != `{"action":"design","version":2,"text":"approved"}` {
		t.Fatalf("unexpected worker input %s", wire)
	}
	var out bytes.Buffer
	if err := worker(bytes.NewReader(wire), &out); err != nil {
		t.Fatal(err)
	}
	var res Result
	if err := json.Unmarshal(out.Bytes(), &res); err != nil || res.InputText != "approved" {
		t.Fatalf("wrong source: %s", out.String())
	}
}

func TestInterruptedRunAndExclusiveAccess(t *testing.T) {
	dir := t.TempDir()
	lock, err := lockDir(dir)
	if err != nil {
		t.Fatal(err)
	}
	defer lock.Close()
	if extra, err := lockDir(dir); err == nil {
		extra.Close()
		t.Fatal("duplicate writer")
	}
	s, err := openCase(dir)
	if err != nil {
		t.Fatal(err)
	}
	c := s.current
	c.Runs = []Run{{ID: "run-1", Action: "draft", Status: "running"}}
	if err := s.save(c); err != nil {
		t.Fatal(err)
	}
	s, err = openCase(dir)
	if err != nil {
		t.Fatal(err)
	}
	run, created, err := s.submit("draft", 0)
	if err != nil || created || run.Status != "failed" || run.FinishedAt != "" || s.current.Version != 0 {
		t.Fatalf("unexpected recovery: %+v", run)
	}
}

func TestReplayDuringDesign(t *testing.T) {
	c := Case{Version: 2, Approved: 2, Runs: []Run{{Action: "design", Status: "running"}}}
	if err := c.review("approve", 2); err != nil {
		t.Fatal(err)
	}
	if c.review("approve", 1) != conflict {
		t.Fatal("stale approval accepted")
	}
}

func TestRejectInvalidRequest(t *testing.T) {
	s, err := openCase(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	const host = "127.0.0.1:8787"
	h := s.handler(host)
	for _, tc := range []struct {
		body, origin string
		want         int
	}{
		{"action=draft&version=0", "http://other.invalid", 403},
		{"action=draft&version=0&version=0", "", 400},
		{"action=revise&version=0", "", 409},
		{"action=draft&version=0&text=override", "", 400},
	} {
		req := httptest.NewRequest("POST", "http://"+host+"/runs", strings.NewReader(tc.body))
		req.Header.Set("Origin", tc.origin)
		req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
		rr := httptest.NewRecorder()
		h.ServeHTTP(rr, req)
		if rr.Code != tc.want || len(s.current.Runs) != 0 {
			t.Fatalf("got %d for %v", rr.Code, tc)
		}
	}
}
