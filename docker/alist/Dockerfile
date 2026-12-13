FROM golang:1.24.4-alpine3.21@sha256:56a23791af0f77c87b049230ead03bd8c3ad41683415ea4595e84ce7eada121a AS builder

RUN apk add --no-cache curl gcc musl-dev patch
WORKDIR /src
RUN curl -fL --retry 3 https://codeload.github.com/AlistGo/alist/tar.gz/9da56bab4d2cf646fa9f36b033a2e372a3a57bd1 -o /tmp/source.tar.gz \
    && printf '%s  %s\n' 59e8a647313ecca6a6baf2cce30224360fef8841a701006811fac3e6157301a5 /tmp/source.tar.gz | sha256sum -c - \
    && tar -xzf /tmp/source.tar.gz --strip-components=1 -C /src \
    && curl -fL --retry 3 https://github.com/AlistGo/alist-web/releases/download/3.45.0/dist.tar.gz -o /tmp/web.tar.gz \
    && printf '%s  %s\n' 408b1822893ba6dd6bbeb4055d6c8b96c178d10f4fbb8e5696cf14dcc88dd2fb /tmp/web.tar.gz | sha256sum -c - \
    && tar -xzf /tmp/web.tar.gz -C /src/public
RUN go mod download

COPY quark-replayable-part.patch /tmp/quark-replayable-part.patch
COPY upload_retry_test.go /src/drivers/quark_uc/upload_retry_test.go
RUN patch -p1 < /tmp/quark-replayable-part.patch \
    && go test -tags=jsoniter ./drivers/quark_uc -run TestQuarkUpload -count=1 \
    && go build -trimpath -tags=jsoniter \
       -ldflags="-s -w -X github.com/alist-org/alist/v3/internal/conf.Version=v3.45.1-quark-replay1 -X github.com/alist-org/alist/v3/internal/conf.GitCommit=9da56ba+quark-replay1 -X github.com/alist-org/alist/v3/internal/conf.WebVersion=3.45.0 -X github.com/alist-org/alist/v3/internal/conf.BuiltAt=2026-12-14" \
       -o /out/alist .

FROM xhofe/alist:v3.45.1@sha256:8c0a41b81e19449f2672806ecf91350a788454ab788922cf9bd29a08431632a6
COPY --chmod=755 --from=builder /out/alist /opt/alist/alist
