package main

import (
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"slices"
	"sync"
	"time"
)

type Draft struct {
	Version int    `json:"version"`
	Text    string `json:"text"`
}

type Run struct {
	ID           string `json:"id"`
	Action       string `json:"action"`
	Role         string `json:"role"`
	Status       string `json:"status"`
	InputVersion int    `json:"inputVersion"`
	Instruction  string `json:"instruction"`
	PID          int    `json:"pid"`
	StartedAt    string `json:"startedAt"`
	FinishedAt   string `json:"finishedAt"`
	Result
}

// Case is the single business page in the demo. Approval lives here, outside the worker.
type Case struct {
	Version  int     `json:"version"`
	Feedback string  `json:"feedback"`
	Approved int     `json:"approved"`
	Drafts   []Draft `json:"drafts"`
	Runs     []Run   `json:"runs"`
}

func (c Case) busy() bool {
	return len(c.Runs) > 0 && c.Runs[len(c.Runs)-1].Status == "running"
}

var conflict = errors.New("当前步骤或版本不匹配，请刷新进度")

func (c *Case) review(action string, v int) error {
	if c.Version != v {
		return conflict
	}
	if (action == "approve" && v == 2 && c.Approved == v) || (action == "return" && v == 1 && c.Feedback != "") {
		return nil
	}
	if c.busy() {
		return conflict
	}
	switch {
	case action == "return" && v == 1:
		c.Feedback = "去掉金额"
	case action == "approve" && v == 2:
		c.Approved = v
	default:
		return conflict
	}
	return nil
}

func (c Case) input(action string, v int) (Input, error) {
	if c.busy() || c.Version != v {
		return Input{}, conflict
	}
	in := Input{Action: action, Version: v}
	if v > 0 {
		in.Text = c.Drafts[v-1].Text
	}
	switch {
	case action == "draft" && v == 0:
		in.Instruction = "客服按筛选条件导出本人可见的订单，不含手机号。"
	case action == "ask" && v == 1 && c.Feedback == "":
		in.Instruction = "能否增加手机号？"
	case action == "revise" && v == 1 && c.Feedback != "":
		in.Instruction = "每次最多 500 条"
		in.Feedback = c.Feedback
	case action == "design" && v == 2 && c.Approved == v:
	// Only the approved artifact crosses into the new role.
	default:
		return Input{}, conflict
	}
	return in, nil
}

type server struct {
	mu      sync.Mutex
	current Case
	path    string
	failed  bool
}

func now() string { return time.Now().UTC().Format(time.RFC3339Nano) }

func openCase(dir string) (*server, error) {
	s := &server{path: filepath.Join(dir, "case.json"), current: Case{Drafts: []Draft{}, Runs: []Run{}}}
	data, err := os.ReadFile(s.path)
	if errors.Is(err, os.ErrNotExist) {
		return s, nil
	}
	if err != nil {
		return nil, err
	}
	if err = json.Unmarshal(data, &s.current); err != nil {
		return nil, err
	}
	c := s.current
	if len(c.Drafts) != c.Version || c.Version < 0 || c.Version > 2 {
		return nil, errors.New("invalid case file")
	}
	if c.busy() {
		r := &c.Runs[len(c.Runs)-1]
		r.Status = "failed"
		r.Output = "运行中断，结果未确认。"
		// No fabricated exit timestamp or automatic replay after a restart.
		if err = s.save(c); err != nil {
			return nil, err
		}
	}
	return s, nil
}

func (s *server) save(next Case) error {
	temp, err := os.CreateTemp(filepath.Dir(s.path), ".case-*")
	if err != nil {
		return err
	}
	defer os.Remove(temp.Name())
	err = json.NewEncoder(temp).Encode(next)
	if err == nil {
		err = temp.Sync()
	}
	if closeErr := temp.Close(); err == nil {
		err = closeErr
	}
	if err != nil {
		return err
	}
	if err = os.Rename(temp.Name(), s.path); err != nil {
		return err
	}
	s.current = next
	return nil
}

// This fixed demo has one logical operation per (action, input version).
func (s *server) submit(action string, v int) (Run, bool, error) {
	c := s.current
	for _, r := range c.Runs {
		if r.Action == action && r.InputVersion == v {
			return r, false, nil
		}
	}
	in, err := c.input(action, v)
	if err != nil {
		return Run{}, false, err
	}
	role := "analyst"
	if action == "design" {
		role = "designer"
	}
	run := Run{
		ID: fmt.Sprintf("run-%d", len(c.Runs)+1), Action: action, Role: role,
		InputVersion: v, Instruction: in.Instruction, Status: "running", StartedAt: now(),
	}
	c.Runs = append(slices.Clone(c.Runs), run)
	if err = s.save(c); err != nil {
		return Run{}, false, err
	}
	go s.finish(in)
	return run, true, nil
}

func (s *server) finish(in Input) {
	result, pid, err := execute(in)
	finished := now()
	s.mu.Lock()
	defer s.mu.Unlock()
	c := s.current
	c.Runs = slices.Clone(c.Runs)
	run := &c.Runs[len(c.Runs)-1]
	run.PID, run.FinishedAt = pid, finished
	if err != nil {
		run.Status, run.Output = "failed", "本地执行失败，结果未确认。"
	} else {
		run.Status, run.Result = "succeeded", result
		if in.Action == "draft" || in.Action == "revise" {
			c.Version++
			c.Drafts = append(slices.Clone(c.Drafts), Draft{c.Version, result.Output})
		}
	}
	if s.save(c) != nil {
		s.failed = true
	}
}
