# Независимый образ эмулятора платёжного провайдера (контракт ЮKassa).
# Выделен отдельно от apps/payment, чтобы ветки impl/python и impl/java
# заменяли только сервис платежей, не затрагивая эмулятор внешнего банка.

FROM node:22-alpine AS builder
WORKDIR /app
COPY infra/provider-emulator/package.json infra/provider-emulator/tsconfig.json ./
RUN npm install --no-save typescript@5.7.3 @types/node@22
COPY infra/provider-emulator/src ./src
RUN npx tsc -p tsconfig.json

FROM node:22-alpine AS runtime
WORKDIR /app
ENV NODE_ENV=production
COPY --from=builder --chown=node:node /app/dist ./dist
USER node
EXPOSE 3010
HEALTHCHECK --interval=5s --timeout=3s --start-period=5s --retries=10 \
    CMD node -e "fetch('http://127.0.0.1:3010/health').then(r=>process.exit(r.ok?0:1)).catch(()=>process.exit(1))"
CMD ["node", "dist/main.js"]
