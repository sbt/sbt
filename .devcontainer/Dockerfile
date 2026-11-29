FROM sbtscala/scala-sbt:eclipse-temurin-17_1.x

ARG NODE_VERSION=20

ARG TZ
ENV TZ="$TZ"

ARG CLAUDE_CODE_VERSION=latest

# Install basic development tools and iptables/ipset
RUN apt-get update && apt-get install -y --no-install-recommends \
  less \
  git \
  procps \
  sudo \
  fzf \
  zsh \
  man-db \
  unzip \
  gnupg2 \
  gh \
  iptables \
  ipset \
  iproute2 \
  dnsutils \
  aggregate \
  jq \
  nano \
  vim \
  curl \
  wget \
  nodejs \
  npm \
  build-essential \
  zlib1g-dev \
  && apt-get clean && rm -rf /var/lib/apt/lists/*

# GraalVM native-image toolchain for sbtn; x86_64 Linux links sbtn statically against musl
ARG ZLIB_VERSION=1.3.1
RUN if [ "$(dpkg --print-architecture)" = "amd64" ]; then \
    apt-get update && apt-get install -y --no-install-recommends musl-tools musl-dev && \
    apt-get clean && rm -rf /var/lib/apt/lists/* && \
    cd /tmp && \
    curl -fsSL "https://github.com/madler/zlib/releases/download/v${ZLIB_VERSION}/zlib-${ZLIB_VERSION}.tar.gz" | tar xz && \
    cd "zlib-${ZLIB_VERSION}" && \
    CC=musl-gcc ./configure --static --prefix=/usr/local/musl && \
    make && make install && \
    ln -sf /usr/local/musl/lib/libz.a /usr/lib/x86_64-linux-musl/libz.a && \
    ln -sf /usr/bin/musl-gcc /usr/local/bin/x86_64-linux-musl-gcc && \
    cd /tmp && rm -rf "zlib-${ZLIB_VERSION}"; \
  fi

ARG USERNAME=node

RUN usermod -l node sbtuser && \
    usermod -d /home/node -m node

RUN mkdir -p /usr/local/share/npm-global \
  && chown -R $USERNAME /usr/local/share/npm-global

# Persist bash history.
RUN SNIPPET="export PROMPT_COMMAND='history -a' && export HISTFILE=/commandhistory/.bash_history" \
  && mkdir /commandhistory \
  && touch /commandhistory/.bash_history \
  && chown -R $USERNAME /commandhistory

# Set `DEVCONTAINER` environment variable to help with orientation
ENV DEVCONTAINER=true
ENV HOME=/home/node

# Create workspace and config directories and set permissions
RUN mkdir -p /workspace /home/node/.claude && \
  chown -R $USERNAME /workspace /home/node/.claude

WORKDIR /workspace

ARG GIT_DELTA_VERSION=0.18.2
RUN ARCH=$(dpkg --print-architecture) && \
  wget "https://github.com/dandavison/delta/releases/download/${GIT_DELTA_VERSION}/git-delta_${GIT_DELTA_VERSION}_${ARCH}.deb" && \
  sudo dpkg -i "git-delta_${GIT_DELTA_VERSION}_${ARCH}.deb" && \
  rm "git-delta_${GIT_DELTA_VERSION}_${ARCH}.deb"

ARG BAZEL_REMOTE_VERSION=2.6.2
RUN ARCH=$(dpkg --print-architecture) && \
  sudo wget -O /usr/local/bin/bazel-remote "https://github.com/buchgr/bazel-remote/releases/download/v${BAZEL_REMOTE_VERSION}/bazel-remote-${BAZEL_REMOTE_VERSION}-linux-${ARCH}" && \
  sudo chmod +x /usr/local/bin/bazel-remote

# Set up non-root user
USER $USERNAME

# Install global packages
ENV NPM_CONFIG_PREFIX=/usr/local/share/npm-global
ENV PATH=$PATH:/usr/local/share/npm-global/bin

# Set the default shell to zsh rather than sh
ENV SHELL=/bin/zsh

# Set the default editor and visual
ENV EDITOR=vi
ENV VISUAL=vi

# Default powerline10k theme
ARG ZSH_IN_DOCKER_VERSION=1.2.0
RUN sh -c "$(wget -O- https://github.com/deluan/zsh-in-docker/releases/download/v${ZSH_IN_DOCKER_VERSION}/zsh-in-docker.sh)" -- \
  -p git \
  -p fzf \
  -a "source <(fzf --zsh)" \
  -a "export PROMPT_COMMAND='history -a' && export HISTFILE=/commandhistory/.bash_history" \
  -x

# Install Claude
RUN npm install -g @anthropic-ai/claude-code@${CLAUDE_CODE_VERSION}

# Copy and set up firewall script
COPY init-firewall.sh start-bazel-remote.sh /usr/local/bin/
USER root
RUN chmod +x /usr/local/bin/init-firewall.sh /usr/local/bin/start-bazel-remote.sh && \
  echo "$USERNAME ALL=(root) NOPASSWD: /usr/local/bin/init-firewall.sh" > /etc/sudoers.d/node-firewall && \
  chmod 0440 /etc/sudoers.d/node-firewall
USER $USERNAME
