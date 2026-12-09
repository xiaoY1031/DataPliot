# Production deployment requirements

DataPilot production deployments must explicitly set:

```text
SPRING_PROFILES_ACTIVE=production
```

Do not rely on the application's default profile. The default profile is intended only for local
development.

Python analysis and chart generation are disabled by default. Keep both settings disabled unless a
production-safe `PythonExecutionBackend` has been configured:

```text
DATAPILOT_PYTHON_ENABLED=false
DATAPILOT_CHART_ENABLED=false
```

Production startup fails closed if either feature is enabled without a production-safe backend, or
if a local-process backend is registered. The development-only local process backend is not a
Python sandbox and must never be used in production.
