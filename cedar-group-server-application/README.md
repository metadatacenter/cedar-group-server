# CEDAR Group Server

Deployable Dropwizard application module for `cedar-group-server`.

For normal development, start the service with `cedarcli native start microservice group`
(or `cedarcli native start all`). To launch the shaded JAR directly with Java 21 and the CEDAR
native profile loaded:

```bash
java \
  -jar "$CEDAR_HOME/cedar-group-server/cedar-group-server-application/target/cedar-group-server-application-*.jar" \
  server \
  "$CEDAR_HOME/cedar-group-server/cedar-group-server-application/src/main/resources/config.yml"
```

Default local ports:

- Application: `http://127.0.0.1:9009/`
- Admin (health check at `/healthcheck`): `http://127.0.0.1:9109/`

See the [CEDAR backend runbook](https://github.com/metadatacenter/cedar-development/blob/develop/ops/BACKEND-RUNBOOK.md)
for full setup, build, and runtime instructions.
