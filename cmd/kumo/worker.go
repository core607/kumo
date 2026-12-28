package main

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"os"
	"os/exec"
	"strings"
	"time"
)

// This worker implements only the offline order-export fixture. Its stdin is
// the complete application payload. The design role gets no analyst history.
type Input struct {
	Action      string `json:"action"`
	Version     int    `json:"version"`
	Text        string `json:"text,omitempty"`
	Instruction string `json:"instruction,omitempty"`
	Feedback    string `json:"feedback,omitempty"`
}

type Result struct {
	Output    string `json:"output"`
	InputText string `json:"inputText,omitempty"`
}

func worker(r io.Reader, w io.Writer) error {
	var in Input
	d := json.NewDecoder(r)
	d.DisallowUnknownFields()
	if err := d.Decode(&in); err != nil {
		return err
	}
	var res Result
	switch {
	case in.Action == "draft" && in.Version == 0 && in.Instruction != "":
		res.Output = "客服可按筛选条件导出本人有权查看的订单。\n导出字段：订单号、下单时间、状态、金额。"
	case in.Action == "ask" && in.Version == 1 && in.Text != "" && in.Instruction != "":
		res.Output = "当前需求明确排除手机号。若要新增该字段，需要先变更授权范围。需求稿保持不变。"
	case in.Action == "revise" && in.Version == 1 && in.Feedback == "去掉金额" && in.Instruction == "每次最多 500 条":
		res.Output = strings.Replace(in.Text, "、金额", "", 1) + "\n每次最多导出 500 条。超出时提示缩小筛选范围。"
	case in.Action == "design" && in.Version == 2 && in.Text != "" && in.Feedback == "" && in.Instruction == "":
		res.InputText = in.Text
		res.Output = fmt.Sprintf("依据需求 v%d · 订单导出\n权限：在服务端取当前客服可见订单与筛选条件的交集。\n字段：仅返回订单号、下单时间、状态。\n边界：500 条允许导出，查询到第 501 条即停止并提示缩小筛选范围。", in.Version)
	default:
		return fmt.Errorf("invalid fixture input")
	}
	return json.NewEncoder(w).Encode(res)
}

func execute(in Input) (Result, int, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	exe, err := os.Executable()
	if err != nil {
		return Result{}, 0, err
	}
	cmd := exec.CommandContext(ctx, exe, "worker")
	payload, err := json.Marshal(in)
	if err != nil {
		return Result{}, 0, err
	}
	cmd.Stdin = bytes.NewReader(payload)
	var stdout bytes.Buffer
	cmd.Stdout = &stdout
	if err := cmd.Start(); err != nil {
		return Result{}, 0, err
	}
	pid := cmd.Process.Pid
	if err := cmd.Wait(); err != nil {
		return Result{}, pid, err
	}
	var res Result
	if err := json.Unmarshal(stdout.Bytes(), &res); err != nil || res.Output == "" || (in.Action == "design" && res.InputText != in.Text) {
		return Result{}, pid, fmt.Errorf("invalid worker output")
	}
	return res, pid, nil
}
