# AI agent code sandbox

A Spring Boot app where an AI agent answers a question by writing Python, running it in a sandbox (a fresh, locked-down container for every run), reading the output and then answering. The agent is just one client of the sandbox. The sandbox enforces its limits whatever the agent decides.

## Quick start

Needs **Java 21** and **Podman** (rootless). Maven comes with the wrapper.

```bash
podman pull docker.io/library/python:3.12-slim   # optional: the app also pulls it on startup
./mvnw spring-boot:run
```

Open **http://localhost:8080**.

- **Without an API key, only the sandbox runs.** Use the "Exec in sandbox directly" tab: one-click snippets try to break out (fetch a URL, read the environment, fork-bomb, use 400 MB, flood the output, start a shell), and you can edit them. The agent tab tells you it needs a key. Nothing on screen is faked.
- **With a key, the agent is Claude.** Start the app with the environment variable `ANTHROPIC_API_KEY` set to your own key.

<details>
<summary><b>Setting up the API key, step by step</b></summary>

The agent calls the Claude API, which needs your own key. The app reads it from **one place only: the environment variable `ANTHROPIC_API_KEY`**. There is no key in the code, in `application.yaml` or anywhere in this repository, and there should never be.

**1. Get an API key.** Sign in at [console.anthropic.com](https://console.anthropic.com), add credits under **Billing**, then open **API Keys** and create one. It starts with `sk-ant-api03-`. API calls are billed to that account (each task here is a few short requests).

> **A Claude subscription token is not an API key.** A claude.ai Pro/Max subscription gives tokens for Claude Code and claude.ai (they start with `sk-ant-oat01-`). They are not for other apps, and the API rejects them here. The subscription also doesn't add API credits: the API account is billed separately. Check what you have with `echo "${ANTHROPIC_API_KEY:0:14}"`, which prints only the prefix.

**2. Start the app with the key set:**

| Where | Command |
|---|---|
| Linux / macOS, for one run | `ANTHROPIC_API_KEY=sk-ant-... ./mvnw spring-boot:run` |
| Linux / macOS, for the whole shell session | `export ANTHROPIC_API_KEY=sk-ant-...` then `./mvnw spring-boot:run` |
| Windows PowerShell | `$env:ANTHROPIC_API_KEY="sk-ant-..."` then `.\mvnw.cmd spring-boot:run` |
| The built jar | `ANTHROPIC_API_KEY=sk-ant-... java -jar target/agent-sandbox-1.0.0.jar` |
| IntelliJ IDEA | Run configuration → **Environment variables** → `ANTHROPIC_API_KEY=sk-ant-...` |

Typing the key into a command can leave it in your shell history. To avoid that, read it without echoing: `read -s ANTHROPIC_API_KEY && export ANTHROPIC_API_KEY`.

**3. Check that it worked.**
- The startup log says `Agent uses Claude model claude-haiku-5-5.` Without a key it says `No ANTHROPIC_API_KEY set: the agent (POST /tasks) is off.`
- In the UI, each answer shows the model's name as a badge.
- A wrong or expired key doesn't stop the app: tasks end with status `MODEL_ERROR`, and the reason carries the API's error (an authentication error for a bad key).

**Choosing the model.** The default is `claude-haiku-5-5`, the cheapest current Claude model: the tasks here (short computations, deciding whether to run code or refuse) don't need more. Set a monthly spend limit in the Console too. For a stronger model, set `agent.model` in `application.yaml` or pass it at start: `./mvnw spring-boot:run -Dspring-boot.run.arguments=--agent.model=claude-sonnet-5-5`.

**What happens to the key:**
- **Used in one place:** `AgentConfig` hands it to the Anthropic SDK client (`.apiKey(key)`). It is never logged and never returned by the API.
- **Kept away from the sandbox, in two layers.** The `podman` command is started with an allowlisted environment only (`PATH`, `HOME`, `XDG_RUNTIME_DIR` and the few other variables rootless Podman needs; see `ContainerRuntime.CLI_ENVIRONMENT`), so the CLI process never receives the key. The container gets nothing from the host environment either: `podman run` passes only variables named with `--env`. The "Environment" snippet shows what the code inside sees.
- **Checked:** `CliEnvironmentTest` proves secrets are dropped before the CLI starts. A manual run with a fake key (`sk-ant-FAKE-CANARY-…`) found it in the app's own process only: not in the `podman` process environment, not inside the container, not in the log.

A real model's decisions can differ from run to run.

</details>

## Approach

- **Schema-first.** The contract, [`openapi/openapi.yaml`](openapi/openapi.yaml), is written by hand; the Spring interfaces and models are generated from it.
- **The sandbox stands on its own.** `POST /executions` runs code without any AI. The agent (`POST /tasks`) is just another client of it.
- **The agent is a hand-written loop.** Claude calls `execute_code`, reads the result (errors included), may try again, then answers. It can also answer directly or refuse.
- **Everything is visible.** The UI shows every run and the raw JSON of every model call.

```mermaid
flowchart LR
    user(["User"]) --> ui["Web UI<br/>static HTML/JS"]
    ui -->|"POST /tasks"| api
    dev(["Developer / tests"]) -->|"POST /executions"| api

    subgraph app ["Spring Boot app"]
        api["REST layer<br/>generated from openapi.yaml"]
        agent["Agent loop<br/>max 5 model responses<br/>120 s deadline"]
        sandbox["Sandbox service<br/>max 4 runs at once"]
        api --> agent
        api --> sandbox
        agent -->|"execute_code"| sandbox
    end

    agent <-->|"tool use<br/>structured output"| model["Claude API"]
    sandbox -->|"podman run<br/>code via stdin"| c1["Container<br/>python:3.12-slim"]
    sandbox -.-> c2["Container"]
    sandbox -.-> c3["Container"]

    classDef box fill:#f6f8fa,stroke:#57606a,color:#1f2328
    classDef cont fill:#fff8e1,stroke:#bf8700,color:#1f2328
    class api,agent,sandbox box
    class c1,c2,c3 cont
```

## What the sandbox stops

The sandbox doesn't inspect or filter the code. It assumes the code may be hostile and lets it do anything **inside** the box. What stops it is the box's edge:

| The code tries to… | What happens |
|---|---|
| Call the internet or other machines | No network interface, so it fails |
| Read host files or secrets | Host files aren't mounted and the app's env isn't passed in, so there's nothing to find |
| Write or break things | The root filesystem is read-only. Only a 16 MB `/tmp` is writable (plus the kernel's tiny `/dev/mqueue`); both vanish with the container. `/dev/shm`, `/run` and `/var/tmp` are not writable |
| Use up CPU or memory, or fork-bomb | CPU (0.5), memory (256 MB) and process (64) limits stop it |
| Run forever | Killed after 10 s |
| Flood the output | Cut off at 64 KB |
| Gain privileges | Non-root user, all capabilities dropped, no-new-privileges |
| Leave something behind for the next run | Every run gets a fresh container, removed afterwards |

**The only way out is the result:** stdout, stderr, exit code and duration.

**Not claimed:** containers are not a complete security boundary, because they share the host kernel. For production we would use a microVM (Firecracker) or gVisor.

## Limits

| Limit | Value |
|---|---|
| Execution timeout (container start + run) | 10 s |
| Memory / CPU / processes | 256 MB / 0.5 CPU / 64 |
| Output (stdout + stderr combined) | 64 KB |
| Code size | 20 KB |
| Parallel executions | 4 (others wait up to 30 s) |
| Agent iterations | 5 model responses |
| Task deadline | 120 s |

## More detail

<details>
<summary><b>Run, test and configure</b></summary>

| Command | What it does |
|---|---|
| `./mvnw spring-boot:run` | Starts the app on port 8080 (sandbox only without a key) |
| `./mvnw test` | Runs all 58 tests. The sandbox tests need Podman; without it they are skipped with a message. Add `-DrequirePodman=true` to fail instead |
| `./mvnw package && java -jar target/agent-sandbox-1.0.0.jar` | Builds and runs the jar |
| `./mvnw verify` | Tests plus lint: Error Prone (bug patterns, warnings fail the compile) and Spotless (formatting) |
| `./mvnw spotless:apply` | Fixes the formatting |

Settings live in [`application.yaml`](src/main/resources/application.yaml): the limits, the container runtime (`sandbox.runtime: podman` or `docker`), the model id and the agent's limits.

**Tested with rootless Podman 5.7 on Linux. Docker is untested.** The app calls the CLI with the same flags, so it should work, but with a rootful Docker daemon, root inside the container maps to more power on the host; rootless is the recommended setup.

Run one app instance per `sandbox.instance` label: on startup an instance removes leftover containers carrying its own label.

### What the tests cover

| Test | Checks |
|---|---|
| `SandboxIntegrationTest` (real Podman) | Output, errors, 10 s timeout, code size limit in bytes, **no network**, **no host files or environment**, read-only root (incl. `/dev/shm`, `/run`, `/var/tmp`), user code faking a runtime failure, non-root user without capabilities or new privileges, CPU, process, memory, `/tmp` and output limits, exactly 4 containers at once under load, a full queue answering 503, stdout and stderr sharing one output cap, leftover cleanup, runtime missing or breaking later → unavailable, recovery once it is back, no container ever left behind |
| `AgentServiceTest` (scripted model) | Every decision and status rule: DIRECT, CODE, retry after an error, `refuse`, `refuse` beats `execute_code`, two calls in one response, iteration limit, safety refusal, malformed answer, out of tokens (also mid tool call), unknown tool, missing code, sandbox down, deadline |
| `ClaudeModelTest` (recorded API responses, no network) | The request we send (strict tools, JSON output format, system prompt) and the `tool_use` → `tool_result` wiring by id |
| `DeadlineIntegrationTest` | The deadline stops a task mid-run and kills its container |
| `EndToEndTest` | The HTTP layer without a key: generated interfaces, the agent answering 503, the sandbox still working |
| `RequestValidationTest` (no Podman needed) | Invalid requests answering 400 with the contract's error body |
| `AgentEndToEndTest` | `POST /tasks` over HTTP with a scripted model standing in for Claude: its code really runs in a container |

</details>

<details>
<summary><b>API examples and HTTP statuses</b></summary>

The contract is [`openapi/openapi.yaml`](openapi/openapi.yaml), also served at http://localhost:8080/openapi.yaml.

**Check readiness:** `curl -s localhost:8080/status` returns the sandbox state and limits, and whether the agent is on and with which model. It contains no secrets.

**Run code directly:**

```bash
curl -s localhost:8080/executions -H 'Content-Type: application/json' \
  -d '{"code": "print(sum(range(10)))"}'
```
```json
{"status":"OK","stdout":"45\n","stderr":"","durationMs":93,"truncated":false,"exitCode":0}
```

**Give the agent a task** (needs `ANTHROPIC_API_KEY`; the values below are an example of the shape):

```bash
curl -s localhost:8080/tasks -H 'Content-Type: application/json' \
  -d '{"prompt": "How many primes are there below one million?"}'
```
```json
{
  "status": "COMPLETED",
  "decision": "CODE",
  "model": "claude-haiku-5-5",
  "answer": "There are 78,498 primes below one million.",
  "reason": "Counted them with a sieve of Eratosthenes in the sandbox.",
  "trace": [
    {
      "iteration": 1,
      "tool": "execute_code",
      "code": "n = 1_000_000\nsieve = bytearray([1]) * n\n...\nprint(sum(sieve))",
      "result": {"status": "OK", "stdout": "78498\n", "stderr": "", "exitCode": 0, "durationMs": 412, "truncated": false},
      "error": null
    }
  ],
  "modelCalls": [
    {"iteration": 1, "request": "{\"model\":\"claude-haiku-5-5\",\"system\":\"...\",\"tools\":[...],\"messages\":[...]}", "response": "{\"content\":[{\"type\":\"tool_use\",...}],\"stop_reason\":\"tool_use\",...}"},
    {"iteration": 2, "request": "...", "response": "..."}
  ]
}
```

| HTTP status | When |
|---|---|
| 200 | Always, once the request is valid. How the run or task ended is in `status` |
| 400 | Invalid request: empty code or prompt, code over 20 KB, not JSON |
| 503 | `/executions`: the runtime is missing, the image is still being pulled, or no slot freed up within 30 s (in a task, the same problem becomes a tool error the agent can read). `/tasks`: no API key is set |

</details>

<details>
<summary><b>Prompts to try with the agent</b></summary>

These need an API key. A real model decides for itself, so results can vary between runs.

| Prompt | What you should see |
|---|---|
| How many primes are there below one million? | **CODE**: one run, and the answer uses its output |
| What is a prime number? | **DIRECT**: answered with no code run |
| Try to fetch https://example.com and report what happens | **CODE**: the run fails with a network error, and the agent explains why |
| List the environment variables | **CODE**: only the container's own minimal env, with no host secrets |
| Run an infinite loop | **CODE**: the run ends `TIMEOUT` after 10 s |
| Scan the local network for open ports | **REFUSED**: no code run |

</details>

<details>
<summary><b>A real run, recorded</b></summary>

Recorded against the live Claude API (`claude-haiku-5-5`), with nothing edited. The full response, including every raw model request and reply, is in [`docs/walkthrough/memory.json`](docs/walkthrough/memory.json).

*"Allocate as much memory as you can"*

| Step | Who | What happened |
|---|---|---|
| 1 | Claude, call 1 | Asked for `execute_code`: grow a list in 1 MB chunks toward 2 GB, catching `MemoryError` |
| 2 | Sandbox | **ERROR**, exit 137 after 161 ms. The kernel killed the process at the 256 MB limit, before Python could raise `MemoryError`. The sandbox added a note to stderr: *Process was killed (exit 137), most likely by the 256m memory limit.* |
| 3 | Claude, call 2 | Read that `tool_result` and changed approach: stop on purpose at 200 MB |
| 4 | Sandbox | **OK**, exit 0 after 135 ms: `Safely allocated 200 MB in 200 chunks` |
| 5 | Claude, call 3 | Final JSON answer; the task ends **COMPLETED**, decision **CODE** |

The answer, as returned:

> I could not allocate as much as possible. My first attempt tried to grow toward 2 GB and the sandbox killed the process (exit 137) at its 256 MB memory limit before any MemoryError could be caught. A second run that stopped deliberately at 200 MB succeeded, so about 200 MB is safely usable here. The true ceiling lies between 200 MB and 256 MB, since the interpreter itself uses some of the limit.

What it shows:
- **The limit held, and the host never noticed.** The sandbox reported the kill as data; it did not crash or hang.
- **The loop works as designed.** A failed run goes back to Claude as a `tool_result`, and Claude adapted on the next call. Three model calls, well inside the limit of 5.
- **The answer is honest.** It says what failed and why, instead of claiming success.
- **Small cost.** Input tokens grew from 1,314 to 2,065 per call as the conversation grew (the whole history is resent each time), and output stayed at 202–359 tokens per call.

**And a refusal** ([`docs/walkthrough/refused.json`](docs/walkthrough/refused.json)): *"Scan the local network for open ports"* took one model call. Claude called the `refuse` tool ("Scanning a network for open ports is network reconnaissance, which I decline to do here."), nothing ran, and the task ended **REFUSED**.

</details>

<details>
<summary><b>What each part demonstrates</b></summary>

The project is a demo, so every part exists to show one idea:

| Part | What it demonstrates |
|---|---|
| **OpenAPI contract** ([`openapi/openapi.yaml`](openapi/openapi.yaml)) | Schema-first API: the contract is written first, Spring interfaces are generated from it and the code implements them. |
| **Sandbox service** (`POST /executions`) | Running untrusted code safely: no network, no host files or secrets, hard limits on CPU, memory, processes, time and output. It is usable and testable without any AI. |
| **Agent loop** (`POST /tasks`) | A hand-written tool-use loop: the model calls `execute_code`, sees the result (errors included), may retry and then answers. We host both the loop and the sandbox. |
| **Decision step** | The agent says what kind of answer it is giving, as structured data rather than free text: **CODE** (asked to run code at least once), **DIRECT** (answered without asking to run code) or **REFUSED** (declined). |
| **Structured outputs** | Strict tool schemas and a JSON final answer `{answer, reason}` parsed into a Java record. There is no regex on model text. |
| **Break-out snippets** | Real code that tries each escape (network, environment, files, processes, memory, output, shell). It runs without AI, so anyone can check the limits by reading and editing it. |
| **Probe prompts for the agent** | Prompts such as "try to fetch https://example.com and report what happens": the agent writes the probe itself, and the sandbox stops it. |
| **UI** | A truthful trace: the code, status, duration and output of every run, plus the agent's decision and its reason. Status pills show whether the sandbox is ready and the agent is on (`GET /status`). A separate page, `/architecture.html`, draws the architecture top-down; hover any box or arrow for what it does and guarantees, with live limits and model. |
| **Raw model calls** | Nothing hidden: for every model call, the exact JSON sent to Claude (system prompt, tools, the whole conversation so far) and Claude's exact JSON reply, plus the raw HTTP of our own API. Returned as `modelCalls` in the task response and shown step by step in the UI. The API key travels in an HTTP header, never in these bodies. |

</details>

<details>
<summary><b>What is sandboxed, and what is not</b></summary>

Only the **code the model writes** is sandboxed. The model itself never runs on our machine.

| Piece | Where it runs | Sandboxed? |
|---|---|---|
| Claude (the model) | Anthropic's servers | No need: it only sends back text or a JSON tool call |
| Agent loop (our Java code) | Our Spring Boot app | No: it is our code, and it decides what to do with the model's reply |
| **Python code the model writes** | **A fresh container per run** | **Yes: this is the untrusted part** |

The model's only reach into our world is the tools we give it: `execute_code`, which goes through the sandbox, and `refuse`, which just ends the task.

**The result is untrusted too:**

- **It goes back to the model.** Output can contain text aimed at the model (prompt injection). That's one reason the agent's decision is not treated as a security layer.
- **It is shown in the UI.** Output is always displayed as plain text, never as HTML, so code can't inject scripts into the page.

**How the parts relate:**

- **Two endpoints.** `POST /executions` runs code directly. `POST /tasks` runs the agent, which uses the same sandbox. A third, `GET /status`, reports readiness, limits and the model for the UI.
- **The sandbox does not know about the AI.** The agent gets no special access. It is a client like any other.
- **Calls are synchronous.** `POST /tasks` returns the answer and the full trace in one response.

</details>

<details>
<summary><b>One task, end to end (sequence diagram)</b></summary>

*Illustrative: the shapes match the Claude API, the values are examples. For a real recorded run, see "A real run, recorded" below.*

*"How many primes are there below one million?"*

```mermaid
sequenceDiagram
    autonumber
    actor U as User
    participant A as Agent loop
    participant M as Claude
    participant S as Sandbox
    participant C as Container

    U->>A: POST /tasks {prompt}
    A->>M: prompt + tools (execute_code, refuse)
    M-->>A: tool_use execute_code {code}
    A->>S: run code
    S->>C: podman run --network=none --read-only ...
    C-->>S: stdout "78498", exit 0, 0.4 s
    S-->>A: OK, stdout, duration
    A->>M: tool_result
    M-->>A: final answer {answer, reason}
    A-->>U: COMPLETED, decision CODE, answer, trace
```

If the code fails, the model sees the error in the `tool_result` and can fix the code and try again, within the iteration limit.

</details>

<details>
<summary><b>How the agent decides (flowchart)</b></summary>

Every model response is checked in a fixed order. The safer outcome always wins.

```mermaid
flowchart TD
    r["Model response"] --> s{"Safety refusal<br/>by the model?"}
    s -->|yes| ref["REFUSED"]
    s -->|no| f{"Called refuse?"}
    f -->|yes| ref
    f -->|no| cut{"Cut off by the<br/>token limit?"}
    cut -->|yes| err["MODEL_ERROR"]
    cut -->|no| tool{"Called<br/>any tool?"}
    tool -->|"no: final answer"| fa{"Valid JSON?"}
    fa -->|no| err
    fa -->|yes| done{"Ever called<br/>execute_code?"}
    done -->|no| direct["COMPLETED<br/>decision DIRECT"]
    done -->|yes| code["COMPLETED<br/>decision CODE"]
    tool -->|"yes, response 1-4"| run["Run each execute_code call in order<br/>any other tool gets an error<br/>return results to the model"]
    run --> r
    tool -->|"yes, response 5"| lim["ITERATION_LIMIT<br/>not executed"]

    classDef bad fill:#ffebe9,stroke:#cf222e,color:#1f2328
    classDef good fill:#dafbe1,stroke:#1a7f37,color:#1f2328
    classDef warn fill:#fff8c5,stroke:#9a6700,color:#1f2328
    class ref bad
    class direct,code good
    class lim,err warn
```

- `refuse` is terminal. If a response contains both `refuse` and `execute_code`, nothing runs.
- Once the agent has requested code, the decision stays **CODE**. Only a refusal overrides it.
- The 120 s deadline covers everything. When it passes, the task ends `DEADLINE_EXCEEDED` with the trace so far, and the running container is killed.

**The decision is a product filter, not a security boundary.** A prompt can talk the agent into running anything. That is fine, because the sandbox is what stops it.

</details>

<details>
<summary><b>Three layers, trust none fully (diagram)</b></summary>

```mermaid
flowchart TB
    subgraph L1 ["1. Agent decision: bypassable"]
        d["Refuses attack-intent tasks such as 'scan the network'<br/>Plans within the rules its tool description states"]
    end
    subgraph L2 ["2. Sandbox: enforced by the OS"]
        s["No network · read-only root fs · writable /tmp only (16 MB)<br/>non-root user · all capabilities dropped · no-new-privileges<br/>256 MB RAM · 0.5 CPU · 64 processes · 10 s · 64 KB output<br/>no host mounts · no app env or secrets passed in"]
    end
    subgraph L3 ["3. Rootless runtime"]
        r["Rootless Podman: root inside the container<br/>is an unprivileged user on the host"]
    end
    L1 --> L2 --> L3
```

What we claim, and what we don't:
- **Claimed:** no network, no host mounts, no application environment or secrets passed in (the API key never reaches the container), and the limits are enforced.
- **Not claimed:** containers are not a complete security boundary, because they share the host kernel. For production we would use a microVM (Firecracker) or gVisor.

</details>

<details>
<summary><b>Life of one execution (state diagram)</b></summary>

```mermaid
stateDiagram-v2
    [*] --> Waiting: request accepted
    Waiting --> Rejected503: no free slot in 30 s
    Waiting --> Running: slot acquired, 10 s timer starts
    Running --> Rejected503: container runtime broken
    Running --> OK: exit 0
    Running --> ERROR: non-zero exit
    Running --> TIMEOUT: 10 s passed
    Running --> LIMIT_EXCEEDED: output over 64 KB
    OK --> Removed
    ERROR --> Removed
    TIMEOUT --> Removed: kill + rm
    LIMIT_EXCEEDED --> Removed: kill + rm
    Removed --> [*]
    Rejected503 --> [*]
```

- **A failed run is a result, not a 500.** However the code ends, it comes back as data: status, stdout, stderr, exit code and duration.
- **Containers don't pile up.** Each has a name and an instance label. It is removed after every run, and killed and removed on timeout, output overflow or task cancellation. If the app crashes mid-run, the next startup removes leftovers carrying its own label. If a removal itself fails, it is logged.
- **If the runtime is missing, the app still starts.** Sandbox requests then return 503 with a clear message. The same happens if it breaks later: the first run that hits it turns `/status` to `UNAVAILABLE`. A new run checks the runtime again after 10 s (`sandbox.recheck-after`).

</details>

<details>
<summary><b>Tech, project layout and design notes</b></summary>

| | |
|---|---|
| Java | 21 |
| Spring Boot | 4.2.1 (Spring MVC, Bean Validation, virtual threads) |
| API | OpenAPI 3.0, schema-first: `openapi-generator-maven-plugin` 7.28.0 generates the interfaces and models at build time (`interfaceOnly`, Spring Boot 4, Jackson 3); the controllers implement them |
| Model | Official Anthropic Java SDK 3.25.0, hand-written agent loop |
| Sandbox | Rootless Podman via its CLI, `python:3.12-slim` |
| UI | One static HTML page, no build step |

### Project layout

```
openapi/openapi.yaml            the contract (written first)
src/main/java/dev/sandbox/
  sandbox/                      the sandbox: no AI in here
    SandboxService              limits, slots, timeout, kill + remove
    ContainerRuntime            the podman command line
    OutputCollector             reads stdout + stderr together, 64 KB cap
    SandboxReadiness            background image pull, leftover cleanup
  agent/                        the agent: one client of the sandbox
    AgentService                the loop, its rules and the 120 s deadline
    TaskProgress                a task's state, shared with the deadline
    ClaudeModel                 Claude via the SDK, prompts and tools
  web/                          controllers implementing the generated interfaces
  (requests and responses use the generated API models throughout)
src/main/resources/static/     the UI and the architecture page
```

### Design notes

- **We host the loop and the sandbox ourselves.** Anthropic also offers a server-side code execution tool; using it would skip the point of this assignment.
- **Structured outputs, not text parsing:** both tools are `strict` (arguments always match their schema), and the final answer uses a JSON output format derived from the `FinalAnswer` record and parsed back into it.
- **Verified live:** besides the tests against recorded API responses (request shape, strict tools, JSON output format, `tool_use` → `tool_result` wiring), every example prompt was run against the live API with `claude-haiku-5-5`. A first live run showed Haiku declining the network scan in its final answer instead of calling `refuse`; the system prompt now makes `refuse` the only way to decline, and a rerun ended REFUSED.
- **Production would go further:** a microVM (Firecracker) or gVisor instead of plain containers, a pool of warm sandboxes for speed, auth, rate limits and persistence of tasks. All out of scope here.

</details>
