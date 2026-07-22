# Replay Parser

Java 21 replay 解析服务，默认由 Docker Compose 运行在端口 `5600`，输出 line-delimited JSON。

```bash
docker compose build parser
docker compose up -d parser
docker compose logs -f parser
```

修改 parser 源码后必须重新构建镜像；不能只修改后端录入层来适配新的 NDJSON 格式。
