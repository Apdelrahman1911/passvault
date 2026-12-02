FROM node:24-alpine

RUN addgroup -S passvault && adduser -S passvault -G passvault
WORKDIR /app

COPY package.json ./
COPY src/ ./src/

RUN mkdir -p /data && chown -R passvault:passvault /app /data

USER passvault
ENV NODE_ENV=production \
    PASSVAULT_SYNC_HOST=0.0.0.0 \
    PASSVAULT_SYNC_PORT=8443 \
    PASSVAULT_SYNC_DATA_DIR=/data

EXPOSE 8443
VOLUME ["/data"]

HEALTHCHECK --interval=30s --timeout=5s --start-period=10s --retries=3 \
  CMD node -e "const http = require(process.env.PASSVAULT_SYNC_TLS_CERT_PATH ? 'node:https' : 'node:http'); const req = http.get({ host: '127.0.0.1', port: process.env.PASSVAULT_SYNC_PORT || 8443, path: '/healthz', rejectUnauthorized: false }, (res) => process.exit(res.statusCode === 200 ? 0 : 1)); req.on('error', () => process.exit(1));"

CMD ["node", "src/index.js"]
