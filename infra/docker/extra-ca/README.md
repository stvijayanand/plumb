# Extra CA certificates for Docker builds

For machines whose antivirus or corporate proxy inspects HTTPS (for example Norton's Web/Mail Shield), so downloads inside a Docker build fail with `PKIX path building failed`.

Put the inspecting root certificate here as a PEM file (`*.pem` or `*.crt`). The build stage of [`psp-simulator/Dockerfile`](../../../psp-simulator/Dockerfile) adds every such file to its JDK's trusted certificates before running Gradle. They go into the build stage only, never into the image that runs.

Certificate files here are ignored by git. Without any, the build is unchanged.

Norton's root, for example:

```sh
cp "C:/ProgramData/Norton/Antivirus/wscert.pem" infra/docker/extra-ca/norton.pem
```
