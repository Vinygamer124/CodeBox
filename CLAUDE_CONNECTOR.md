# Claude connector for CodeBox

CodeBox 1.4 contains a small MCP server (Streamable HTTP, JSON) that exposes your repositories to Claude.
Claude connects from Anthropic's cloud, so the phone has to be reachable through an HTTPS tunnel.

```
claude.ai  --https-->  tunnel (cloudflared in Termux)  -->  127.0.0.1:8765  (CodeBox)
```

## Setup (about 3 minutes)

1. **CodeBox**: Home > menu > *Claude connector* > switch **Server ON** (allow notifications; the server runs as a foreground service).
2. **Termux** (F-Droid/GitHub build): run
   `pkg install -y cloudflared && cloudflared tunnel --url http://127.0.0.1:8765`
   It prints an address like `https://random-words.trycloudflare.com`.
3. Paste that address in the dialog. CodeBox shows the full **connector URL**: `https://<host>/<secret>/mcp`.
4. **Claude**: Customize > Connectors > Add > Custom (Web) > paste the URL, leave OAuth empty > Add > Connect.
   (Free plan: one custom connector. The URL cannot contain a port number.)
5. Ask Claude: "Use CodeBox: list my repos, add a README section to X, commit and push."

## Tools

list_repos, clone_repo, create_repo, list_files, read_file, write_file, edit_file, make_dir, delete_path, move_path,
search, run_command, git_status, git_diff, git_log, git_commit, git_pull, git_push, git_branches, git_checkout.

## Security

* The server listens on 127.0.0.1 only; the secret in the URL is the only credential. Anyone with the URL can edit your
  repositories and run commands, and `git_push` uses the GitHub token saved in CodeBox. Do not share it.
  Use *Generate new secret key* if it leaks (then update the connector).
* Paths are confined to the repository folder; `.git` cannot be written directly.
* Quick tunnels change address on every restart (update the connector then). For a stable address use a named
  Cloudflare tunnel with your own domain or Tailscale Funnel; keep the `/<secret>/mcp` path.
* Keep the phone awake / exclude CodeBox and Termux from battery optimisation so the tunnel stays up.
