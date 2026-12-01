"""Codex process lifetime and fresh-context restarts after a completed fold."""

from __future__ import annotations

import json
import os
import shutil
import signal
import subprocess
import time
from pathlib import Path
from typing import Any

from agent.store import RunStore


def terminate_group(process: subprocess.Popen[str]) -> None:
    """Stop the CLI and its MCP/build descendants, including when the group leader already exited."""
    try:
        os.killpg(process.pid, signal.SIGTERM)
    except ProcessLookupError:
        return
    try:
        process.wait(timeout=3)
    except subprocess.TimeoutExpired:
        pass
    try:
        os.killpg(process.pid, signal.SIGKILL)
    except ProcessLookupError:
        pass
    process.wait(timeout=3)


def run_captured(
    command: list[str], cwd: Path, timeout: int, environment: dict[str, str] | None = None
) -> subprocess.CompletedProcess[str]:
    with subprocess.Popen(
        command,
        cwd=cwd,
        env=environment,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        start_new_session=True,
    ) as process:
        try:
            stdout, stderr = process.communicate(timeout=timeout)
        except subprocess.TimeoutExpired as exc:
            terminate_group(process)
            captured_stdout, captured_stderr = process.communicate()
            exc.output, exc.stderr = captured_stdout.encode(), captured_stderr.encode()
            raise
        except BaseException:
            terminate_group(process)
            raise
        return subprocess.CompletedProcess(command, process.returncode, stdout, stderr)


def _completed_fold(event: dict[str, Any]) -> bool:
    item = event.get("item", {})
    return (
        event.get("type") == "item.completed"
        and item.get("type") == "mcp_tool_call"
        and item.get("server") == "recosql"
        and item.get("tool") == "fold"
        and not item.get("error")
    )


def _resume_prompt(task: str, store: RunStore) -> str:
    return (
        task + "\n\nCONTROLLER RESUME: The previous fold completed and its active history has been discarded.\n"
        "Continue from the following checkpoint and current bank. Files in the workspace persist.\n"
        "Do not repeat the initial smoke tool sequence. Complete the remaining exploration and generator delivery.\n"
        f"Actions already consumed: {store.action_count}/32 (shared across all sessions).\n"
        "Checkpoint:\n"
        + json.dumps(store.load_json("checkpoint.json", {}), ensure_ascii=False)
        + "\nTemplate bank:\n"
        + json.dumps(store.load_json("bank.json", []), ensure_ascii=False)
    )


def run_codex(
    command: list[str], environment: dict[str, str], workspace: Path, task: str, output_dir: Path, timeout: float = 3600
) -> subprocess.CompletedProcess[str]:
    """A fold tool result ends one active history; the next exec receives only durable state."""
    store = RunStore(output_dir)
    deadline = time.monotonic() + timeout
    sessions: list[dict[str, Any]] = []
    last_fold = 0
    events_path = output_dir / "react-events.jsonl"
    prompt = task
    with (
        events_path.open("a", encoding="utf-8") as stdout,
        (output_dir / "codex-stderr.log").open("a", encoding="utf-8") as stderr,
    ):
        while True:
            number = len(sessions) + 1
            prompt_path = store.root / "prompts" / f"session-{number:02d}.md"
            prompt_path.parent.mkdir(exist_ok=True)
            prompt_path.write_text(prompt, encoding="utf-8")
            stdout.write(
                json.dumps(
                    {"type": "recosql.user_message", "session": number, "role": "user", "text": prompt},
                    ensure_ascii=False,
                )
                + "\n"
            )
            stdout.flush()
            start_offset = events_path.stat().st_size
            session: dict[str, Any] = {
                "session": number,
                "prompt_path": str(prompt_path.relative_to(store.root)),
                "status": "running",
                "starting_action": store.action_count,
            }
            sessions.append(session)
            store.save_json("react-sessions.json", sessions)
            session_command = list(command)
            final_path = output_dir / f"codex-session-{number:02d}-final.json"
            if "--output-last-message" in session_command:
                session_command[session_command.index("--output-last-message") + 1] = str(final_path)
            process = subprocess.Popen(
                session_command,
                cwd=workspace,
                env=environment,
                stdin=subprocess.PIPE,
                stdout=stdout,
                stderr=stderr,
                text=True,
                start_new_session=True,
            )
            try:
                if process.stdin is None:
                    raise RuntimeError("Codex stdin is unavailable.")
                process.stdin.write(prompt)
                process.stdin.close()
                folded = False
                fold_requested = False
                active_items: set[str] = set()
                pending = ""
                with events_path.open(encoding="utf-8") as reader:
                    reader.seek(start_offset)
                    while True:
                        pending += reader.read()
                        lines = pending.split("\n")
                        pending = lines.pop()
                        for line in lines:
                            try:
                                event = json.loads(line)
                            except json.JSONDecodeError:
                                continue
                            checkpoint = store.load_json("checkpoint.json", {})
                            item = event.get("item", {})
                            if event.get("type") == "item.started" and item.get("type") in {
                                "mcp_tool_call",
                                "command_execution",
                            }:
                                active_items.add(item["id"])
                            elif event.get("type") == "item.completed":
                                active_items.discard(item.get("id", ""))
                            if _completed_fold(event) and checkpoint.get("action", 0) > last_fold:
                                fold_requested = True
                                last_fold = checkpoint["action"]
                        folded = fold_requested and not active_items
                        if folded:
                            terminate_group(process)
                            session.update(status="folded", fold_action=last_fold, exit_code=process.returncode)
                            break
                        if process.poll() is not None:
                            session.update(
                                status="completed" if process.returncode == 0 else "failed",
                                exit_code=process.returncode,
                            )
                            break
                        if time.monotonic() >= deadline:
                            raise TimeoutError(f"Codex exceeded the {timeout:g}s whole-run timeout.")
                        time.sleep(0.05)
            except BaseException as exc:
                terminate_group(process)
                session.update(status="failed", error=str(exc), exit_code=process.returncode)
                raise
            finally:
                if process.stdin and not process.stdin.closed:
                    process.stdin.close()
                session["ending_action"] = store.action_count
                store.save_json("react-sessions.json", sessions)
            if not folded:
                if final_path.exists():
                    shutil.copy2(final_path, output_dir / "codex-final.json")
                return subprocess.CompletedProcess(command, process.returncode)
            prompt = _resume_prompt(task, store)
            if time.monotonic() >= deadline:
                raise TimeoutError(f"Codex exceeded the {timeout:g}s whole-run timeout.")
