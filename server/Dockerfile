# DayTrace 自建同步服务端镜像：仅 Python 标准库，无第三方依赖。
# 固定 Python 版本（升级时同步改此处并重跑 server/tests）。
FROM python:3.12.7-slim-bookworm

# 非 root 运行；数据卷 /data 归该用户所有。
RUN groupadd --system daytrace \
    && useradd --system --gid daytrace --home-dir /app --shell /usr/sbin/nologin daytrace \
    && mkdir -p /app /data \
    && chown -R daytrace:daytrace /app /data

WORKDIR /app
COPY daytrace_server.py /app/daytrace_server.py

USER daytrace
ENV DAYTRACE_HOST=0.0.0.0 \
    DAYTRACE_PORT=8787 \
    DAYTRACE_DATA_DIR=/data \
    PYTHONUNBUFFERED=1
EXPOSE 8787
VOLUME ["/data"]

# 健康检查走标准库 urllib，不依赖 curl/wget。
HEALTHCHECK --interval=30s --timeout=5s --start-period=10s --retries=3 \
    CMD python3 -c "import urllib.request,sys; sys.exit(0 if urllib.request.urlopen('http://127.0.0.1:8787/healthz', timeout=4).status == 200 else 1)"

ENTRYPOINT ["python3", "/app/daytrace_server.py"]
CMD ["serve"]
