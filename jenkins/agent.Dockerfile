# The machine that runs the builds of every project, with every tool their scripts need.
# Tools come from their official images, each with a fixed version. A project that needs a
# new tool adds it here (see README.md).
FROM jenkins/ssh-agent:latest-jdk21

RUN apt-get update -q \
  && apt-get install -qy --no-install-recommends build-essential curl jq openssl \
  && rm -rf /var/lib/apt/lists/*

# Shared by all projects
COPY --from=node:22 /usr/local/bin/node /usr/local/bin/node
COPY --from=node:22 /usr/local/lib/node_modules /usr/local/lib/node_modules
COPY --from=docker:29-cli /usr/local/bin/docker /usr/local/bin/docker
COPY --from=docker:29-cli /usr/local/libexec/docker/cli-plugins /usr/local/libexec/docker/cli-plugins
COPY --from=hashicorp/terraform:1.17.3 /bin/terraform /usr/local/bin/terraform
COPY --from=koalaman/shellcheck:v0.11.0 /bin/shellcheck /usr/local/bin/shellcheck
COPY --from=zricethezav/gitleaks:v8.30.1 /usr/bin/gitleaks /usr/local/bin/gitleaks
COPY --from=aquasec/trivy:0.77.0 /usr/local/bin/trivy /usr/local/bin/trivy

# Go (Migration Rehearsal)
COPY --from=golang:1.27.5 /usr/local/go /usr/local/go
COPY --from=golangci/golangci-lint:v2.14.0 /usr/bin/golangci-lint /usr/local/bin/golangci-lint

# Builds start with the normal PATH, so everything gets a link in a folder of it. pnpm for
# both web apps; the Vercel CLI for Atrium's deploys; Chromium with its system libraries for Tracklane's end-to-end tests, at the
# Playwright version that Tracklane uses.
ENV PLAYWRIGHT_BROWSERS_PATH=/ms-playwright
RUN ln -s /usr/local/go/bin/go /usr/local/go/bin/gofmt /usr/local/bin/ \
  && ln -s ../lib/node_modules/npm/bin/npm-cli.js /usr/local/bin/npm \
  && ln -s ../lib/node_modules/npm/bin/npx-cli.js /usr/local/bin/npx \
  && npm install --global pnpm@10.28.0 vercel@69.12.0 \
  && npx --yes playwright@1.63.0 install --with-deps chromium \
  && rm -rf /var/lib/apt/lists/* \
  && mkdir -p /ci/tmp /ci/cache \
  && chown -R jenkins:jenkins /ci /ms-playwright \
  && for tool in go node pnpm vercel docker golangci-lint terraform shellcheck gitleaks trivy; do command -v "$tool" || exit 1; done
