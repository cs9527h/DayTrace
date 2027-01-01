# DayTrace 自建同步服务端镜像：仅 Python 标准库，无第三方依赖。
# 固定 Python 版本（升级时同步改此处并重跑 server/tests）。
FROM python:3.12.7-slim-bookworm

ENV PYTHONUNBUFFERED=1 \
    PYTHONDONTWRITEBYTECODE=1 \
    PIP_NO_CACHE_DIR=1 \
    DAYTRACE_HOST=0.0.0.0 \
    DAYTRACE_PORT=8787 \
    DAYTRACE_DATA_DIR=/data

# 非 root 运行（固定数字 UID/GID，配合只读根文件系统）；
# 数据卷 /data 归该用户所有，命名卷首次挂载继承此属主。
RUN groupadd --system --gid 10001 daytrace \
    && useradd --system --uid 10001 --gid daytrace \
        --home-dir /app --shell /usr/sbin/nologin daytrace \
    && mkdir -p /app /data \
    && chown -R daytrace:daytrace /app /data \
    && chmod 700 /data

WORKDIR /app
COPY --chown=daytrace:daytrace daytrace_server.py /app/daytrace_server.py

USER 10001:10001
EXPOSE 8787
VOLUME ["/data"]

# 健康检查走标准库 urllib，不依赖 curl/wget；端口跟随环境变量。
HEALTHCHECK --interval=30s --timeout=5s --start-period=10s --retries=3 \
    CMD python3 -c "import os,urllib.request,sys; port=os.environ.get('DAYTRACE_PORT','8787'); sys.exit(0 if urllib.request.urlopen(f'http://127.0.0.1:{port}/healthz', timeout=4).status == 200 else 1)"

# SIGTERM 优雅停机（服务端已处理，WAL checkpoint 后退出）。
STOPSIGNAL SIGTERM
ENTRYPOINT ["python3", "/app/daytrace_server.py"]
CMD ["serve"]
