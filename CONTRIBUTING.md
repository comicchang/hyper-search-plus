# Contributing

1. Fork the repository and create a feature branch.
2. Keep pure ranking/scoring logic inside `SmartScoreEngine.java` with accompanying JVM unit tests in `tests/SmartScoreEngineTest.java`.
3. Run `make check` locally and verify Java tests, sanitization, binary allowlist, and `inject_dex.py` checks all pass.
4. Never commit local toolchain paths, real usage databases, or `out/` build artifacts.
