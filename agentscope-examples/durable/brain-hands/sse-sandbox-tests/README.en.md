# Run workspace tests in a sandbox over SSE

[简体中文](README.md)

Brain registers the frozen `run_tests` contract on an offline ReAct agent. Hands connects to Brain over SSE. It accepts the configured demo namespace, binding and command, selects the Session's sandbox and executes `python3 -m doctest -v calculations.py`. Brain prints the actual test output returned by Hands.

Hands seeds each local workspace with a small Python module containing two doctests. The example uses host permissions and requires a POSIX shell and Python 3 on Hands. Run the example with Java 17+ and Maven. Spring Boot hosts the Brain WebFlux routes on loopback. Each process owns its SQLite store. The Brain gets its private route builder from `agentscope-durable-webflux-spring-boot-starter`. Hands connects with the outbound client in `agentscope-durable-worker`.

Build both JARs from the repository root with Java 17+ and Maven.

```sh
bash agentscope-examples/durable/brain-hands/sse-sandbox-tests/run.sh --compile-only
```

In terminal 1, start Brain. It submits a turn and waits up to two minutes for Hands.

```sh
java -jar agentscope-examples/durable/brain-hands/sse-sandbox-tests/target/agentscope-durable-example-sse-sandbox-tests-brain.jar
```

When Brain prints `Brain listening at http://127.0.0.1:8088/hands/`, start Hands in terminal 2 from the same repository root.

```sh
java -jar agentscope-examples/durable/brain-hands/sse-sandbox-tests/target/agentscope-durable-example-sse-sandbox-tests-hands.jar
```

Brain prints the doctest report ending in `Test passed.` and exits. Stop Hands with Ctrl+C.
Each Brain run submits a new request in the same Session.

The example uses loopback HTTP for two processes on one machine. To change the port, pass `--durable.sse-sandbox-tests.endpoint=http://127.0.0.1:8090/hands/` to both JARs. The two SQLite directories default to `durable-sse-sandbox-tests-data/brain` and `durable-sse-sandbox-tests-data/hands`. Override each separately with `--durable.sse-sandbox-tests.data-directory=<directory>`.
