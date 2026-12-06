# World Autofish Cloud: one image with the backend and the built website.
#
#   docker build -t world-autofish .
#   docker run -p 8080:8080 -e DATABASE_URL=postgres://... -e SETUP_TOKEN=... world-autofish

FROM node:22-slim AS build
WORKDIR /app

# The website
COPY web/package.json web/package-lock.json web/
RUN cd web && npm ci
COPY shared shared
COPY web web
RUN cd web && npm run build

# The backend
COPY server/package.json server/package-lock.json server/
RUN cd server && npm ci
COPY server server
RUN cd server && npm run build && npm prune --omit=dev

FROM node:22-slim
ENV NODE_ENV=production
WORKDIR /app/server
COPY --from=build /app/server/package.json ./
COPY --from=build /app/server/node_modules ./node_modules
COPY --from=build /app/server/dist ./dist
COPY --from=build /app/server/migrations ./migrations
COPY --from=build /app/web/dist /app/web/dist
ENV WEB_DIST=/app/web/dist PORT=8080
EXPOSE 8080
USER node
# Brings the database up to date, then serves. Both are safe to repeat.
CMD ["sh", "-c", "node dist/server/src/migrate.js && exec node dist/server/src/index.js"]
