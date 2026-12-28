import {useEffect, useRef} from "react";
import {useCase} from "./useCase.js";

const steps = [
  ["draft", "起草", "起草需求", "请需求分析 Agent 按原始需求起草第一版。"],
  ["ask", "追问", "发起追问", "能否增加手机号？", "只记录答复，保留 v1 原文。"],
  ["return", "退回", "退回修改", "去掉金额", "退回 v1 并记录意见，暂不生成新稿。"],
  ["revise", "修订", "生成修订稿", "每次最多 500 条", "结合 v1 和退回意见生成 v2。"],
  ["approve", "批准", "批准 v2", "确认采用修订稿？", "批准后由你发起技术设计。"],
  ["design", "设计", "生成技术设计", "将 v2 交给技术设计 Agent。", "只传递获批的正文，讨论记录留在需求分析节点。"],
];

function Documents({state, design, inputRef}) {
  const {version, approved, drafts, feedback} = state;
  const status = approved ? "已批准 v2" : version === 2 ? "待批准" :
    feedback ? "已退回" : version ? "待评审" : "原始需求";
  return <section className="paper">
    <h2>需求文档 <span id="status">{status}</span></h2>
    <p className="request">客服按筛选条件导出本人可见的订单，不含手机号。</p>
    {!drafts.length && <div id="empty">
      <svg aria-hidden="true" viewBox="0 0 64 64">
        <path d="M9 14 38 7l10 42-29 7Z" fill="#d4eae5" stroke="none"/>
        <path d="M19 10h22l11 11v33H19Z" fill="white"/>
        <path d="M41 10v11h11M26 27h19M26 34h19M26 41h11"/>
      </svg>
      <strong>等待起草</strong>起草后可以追问、退回修改和对比版本。
    </div>}
    <div id="drafts">{drafts.map(draft => {
      const old = draft.version < version;
      const label = old ? "原稿" : draft.version === 2 ? "修订稿" : "初稿";
      return <article key={draft.version} className={old ? "previous" : ""}>
        <h3>{label} · v{draft.version}</h3>
        <p>{draft.text}</p>
      </article>;
    })}</div>
    <div id="design">{design?.status === "succeeded" && <>
      <h3>技术设计</h3>
      <p>{design.output}</p>
      <details ref={inputRef}>
        <summary>查看实际输入 · v{design.inputVersion}</summary>
        <p>{design.inputText}</p>
      </details>
    </>}</div>
  </section>;
}

function Discussion({ask, feedback, revise}) {
  return <section className="discussion">
    <h2>讨论与意见</h2>
    <div id="messages">
      {ask && <p><strong>发起人追问</strong>{ask.instruction}</p>}
      {ask?.status === "succeeded" && <p><strong>需求分析</strong>{ask.output}</p>}
      {feedback && <p><strong>评审人退回</strong>{feedback}</p>}
      {revise && <p><strong>发起人补充</strong>{revise.instruction}</p>}
      {!ask && !feedback && !revise && "追问和退回意见会记录在这里。"}
    </div>
  </section>;
}

function clock(value) {
  const d = new Date(value);
  return value && Number.isFinite(d.getTime()) ?
    d.toLocaleTimeString("zh-CN", {hour12: false}) + "." +
      String(d.getMilliseconds()).padStart(3, "0") : "—";
}

function History({runs, failureRef}) {
  const status = {running: "运行中", succeeded: "已完成", failed: "失败"};
  return <section className="history">
    <h2>运行记录 <span id="count">{runs.length} 次</span></h2>
    <div id="runs">
      {!runs.length && "尚未运行。每次调用都会启动独立进程，等待审批时不占用进程。"}
      {runs.map(run => {
        const failed = run.status === "failed";
        const title = run.role === "designer" ? "技术设计" : "需求分析";
        const step = steps.find(([key]) => key === run.action);
        return <details key={run.id} className={failed ? "failed-run" : ""} ref={failed ? failureRef : null}>
          <summary>
            <strong>{title} · {step[1]}</strong>
            <span>本地 PID {run.pid || "—"}</span>
            <span>{clock(run.startedAt)} → {clock(run.finishedAt)}</span>
            <b className={run.status}>{status[run.status]}</b>
          </summary>
          <p>{["运行 " + run.id, run.inputVersion ? "输入 v" + run.inputVersion : "输入 原始需求",
            "启动 " + run.startedAt, "退出 " + (run.finishedAt || "—"), run.output].join("\n")}</p>
        </details>;
      })}
    </div>
  </section>;
}

export default function Review() {
  const {state, busy, error, sync} = useCase();
  const next = useRef(null);
  const refresh = useRef(null);
  const failure = useRef(null);
  const input = useRef(null);
  const returnFocus = useRef(false);
  const runs = Object.fromEntries(state.runs.map(run => [run.action, run]));
  const active = state.runs.some(run => run.status === "running");
  const failed = state.runs.some(run => run.status === "failed");
  const done = {draft: state.version >= 1, ask: runs.ask?.status === "succeeded", return: !!state.feedback,
    revise: state.version >= 2, approve: state.approved === 2, design: runs.design?.status === "succeeded"};
  const skip = key => key === "ask" && !runs.ask && !!state.feedback;
  const index = steps.findIndex(([key]) => !done[key] && !skip(key));
  const [key, label, button, prompt, hint] = steps[index] || [];
  const finished = failed || index < 0;

  useEffect(() => {
    if (busy || (active && !error) || !returnFocus.current) return;
    returnFocus.current = false;
    if (document.activeElement === document.body || document.activeElement === next.current) {
      (error ? refresh : next).current.focus({preventScroll: true});
    }
  }, [busy, error, active, state]);

  function advance(event) {
    // A double-click must not approve a draft that just appeared.
    if (event.detail > 1) return;
    if (finished) {
      const target = failed ? failure.current : input.current;
      target.open = true;
      target.querySelector("summary").focus({preventScroll: true});
      target.scrollIntoView({block: "center"});
    } else {
      returnFocus.current = document.activeElement === next.current;
      sync(key, state.version);
    }
  }

  return <>
    <a className="skip" href="#next">跳至当前操作</a>
    <header>
      <div className="wrap bar">
        <svg className="mark" aria-hidden="true" viewBox="0 0 32 32">
          <path d="M10 23a6 6 0 0 1 0-12 7 7 0 0 1 13 3 4.5 4.5 0 0 1-1 9h-6" />
          <path d="m12 18 4-4m-4 4 4 4" />
        </svg>
        <b>Kumo</b><span className="product">需求评审</span>
        <span className="mode">Go · React · 离线模板</span>
        <button ref={refresh} id="refresh" type="button" disabled={busy} onClick={() => sync()}>
          <svg aria-hidden="true" viewBox="0 0 24 24"><path d="M20 10a8 8 0 1 0-1 7M20 4v6h-6"/></svg>
          刷新进度
        </button>
      </div>
    </header>
    <main className="wrap">
      <div className="intro">
        <h1>客服订单导出</h1><code>REQ-42</code>
        <span>固定案例 · 人工审批由示例业务页模拟</span>
      </div>
      <ol id="steps" aria-label="评审进度">{steps.map(([id, title], i) =>
        <li key={id} className={done[id] ? "done" : ""} aria-current={i === index ? "step" : undefined}>
          <span>{done[id] ? "✓" : skip(id) ? "–" : i + 1}</span>{title}
        </li>)}</ol>
      <p id="error" role="alert">{error}</p>
      <div className="workspace">
        <Documents state={state} design={runs.design} inputRef={input}/>
        <section className="action">
          <div aria-live="polite" aria-atomic="true">
            <p id="caption">{failed ? "本次运行失败" : finished ? "交接完成" : "0" + (index + 1) + " / 06　" + label}</p>
            <h2 id="prompt">{failed ? "请检查运行记录" : finished ? "技术设计已生成" : prompt}</h2>
            <p id="hint">{failed ? "使用新的数据目录可重新演示。" : finished ? "可展开实际输入，核对它与获批的 v2。" :
              hint || "本案例使用固定指令，无需连接模型。"}</p>
          </div>
          <button ref={next} id="next" type="button" disabled={busy || active || !!error} onClick={advance}>
            {failed ? "查看运行记录" : finished ? "查看技术设计" : active ? "运行中…" : button}
          </button>
        </section>
        <Discussion ask={runs.ask} feedback={state.feedback} revise={runs.revise}/>
      </div>
      <History runs={state.runs} failureRef={failure}/>
    </main>
  </>;
}
