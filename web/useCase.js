import {useCallback, useEffect, useRef, useState} from "react";

async function request(path, signal, options = {}) {
  const response = await fetch(path, {
    ...options, cache: "no-store", signal: AbortSignal.any([signal, AbortSignal.timeout(10000)]),
  });
  const result = await response.json();
  if (!response.ok) throw new Error(result.error || "请求失败");
  return result;
}

export function useCase() {
  const [state, setState] = useState({version: 0, runs: [], drafts: []});
  const [busy, setBusy] = useState(true);
  const [error, setError] = useState("");
  const current = useRef(null);
  const timer = useRef(null);

  const sync = useCallback(async function sync(action, version) {
    if (current.current) return;
    clearTimeout(timer.current);
    const controller = new AbortController();
    const {signal} = controller;
    current.current = controller;
    setError("");
    setBusy(true);
    try {
      if (action) {
        const path = ["return", "approve"].includes(action) ? "/api/review" : "/runs";
        await request(path, signal, {method: "POST", body: new URLSearchParams({action, version})});
      }
      // A mutation may already have completed. Poll only the read endpoint.
      const updated = await request("/api/case", signal);
      if (signal.aborted) return;
      setState(updated);
      if (updated.runs.some(run => run.status === "running")) {
        timer.current = setTimeout(sync, 500);
      }
    } catch (failure) {
      if (!signal.aborted) {
        const message = failure.message;
        setError(message.includes("刷新进度") ? message : message + "。请刷新进度，核对当前状态。");
      }
    } finally {
      if (!signal.aborted) {
        current.current = null;
        setBusy(false);
      }
    }
  }, []);

  useEffect(() => {
    sync();
    return () => {
      current.current?.abort();
      current.current = null;
      clearTimeout(timer.current);
    };
  }, [sync]);

  return {state, busy, error, sync};
}
