# RecoSQL Agent

Codex CLI `0.161.0` · GPT-6 Luna · `xhigh` · MCP · WHERE-TLP.

Requires uv, Node.js/npm (`npx` on PATH), Java 11+, Maven, Docker, Codex login, and `../sqlancer-plus-plus`.

```sh
cd agent
uv sync --dev
cp .env.example .env  # fill in Serper and Crawl4AI settings
npx --yes @openai/codex@0.161.0 login
docker compose -f docker-compose.crawl4ai.yml up -d
uv run recosql run --smoke --dbms duckdb
```

Each run uses a clean SQLancer++ copy. Messages, tool calls, SQL, results, and the final generator with its replay script are saved in `output/<run-id>/`.
