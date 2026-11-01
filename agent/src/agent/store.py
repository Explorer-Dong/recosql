"""Small JSON artifact store for one agent run."""

from __future__ import annotations

import json
import threading
import uuid
from collections.abc import Callable
from datetime import UTC, datetime
from pathlib import Path
from typing import Any

from agent.config import MAX_ACTIONS, run_dir

_LOCKS: dict[Path, Any] = {}
_REGISTRY_LOCK = threading.Lock()


class RunStore:
    def __init__(self, root: Path | None = None) -> None:
        self.root = (root or run_dir()).resolve()
        self.root.mkdir(parents=True, exist_ok=True)
        with _REGISTRY_LOCK:
            self._lock = _LOCKS.setdefault(self.root, threading.RLock())

    @property
    def action_count(self) -> int:
        with self._lock:
            return self._read_action_count()

    def _read_action_count(self) -> int:
        path = self.root / "action-count.txt"
        return int(path.read_text(encoding="utf-8")) if path.exists() else 0

    def record(self, tool: str, arguments: Any, result: Any, action: int | None = None) -> None:
        event = {
            "time": datetime.now(UTC).isoformat(),
            "tool": tool,
            "arguments": arguments,
            "result": result,
            "action": action,
        }
        with self._lock, (self.root / "tool-events.jsonl").open("a", encoding="utf-8") as file:
            file.write(json.dumps(event, ensure_ascii=False, default=str) + "\n")

    def take_action(self, tool: str) -> int | None:
        """Count a model-selected tool action and enforce the 32-action budget."""
        with self._lock:
            count = self._read_action_count()
            if count >= MAX_ACTIONS:
                return None
            count += 1
            self.save_json("action-count.txt", count)
            return count

    def save_json(self, name: str, value: Any) -> Path:
        path = self.root / name
        path.parent.mkdir(parents=True, exist_ok=True)
        temp = path.with_name(f".{path.name}.{uuid.uuid4().hex}.tmp")
        with self._lock:
            temp.write_text(json.dumps(value, ensure_ascii=False, indent=2, default=str) + "\n", encoding="utf-8")
            temp.replace(path)
        return path

    def load_json(self, name: str, default: Any = None) -> Any:
        path = self.root / name
        with self._lock:
            if not path.exists():
                return default
            return json.loads(path.read_text(encoding="utf-8"))

    def update_json(self, name: str, update: Callable[[Any], Any], default: Any = None) -> Any:
        """Hold one shared per-run lock across a complete read/modify/write operation."""
        with self._lock:
            value = update(self.load_json(name, default))
            self.save_json(name, value)
            return value


def get_store() -> RunStore:
    # Instances share the run lock and read counters from disk, including after a folded restart.
    return RunStore()
