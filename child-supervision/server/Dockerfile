FROM node:22-alpine

# Prisma's musl query engine links against OpenSSL, which alpine doesn't ship by default.
# Without this the client fails at runtime with an unhelpful "could not locate engine".
RUN apk add --no-cache openssl

WORKDIR /app

# Dependencies first so a source-only change doesn't reinstall the world.
# The schema is copied ahead of `npm install` because the package's postinstall hook
# runs `prisma generate`, which needs it to exist.
COPY package.json package-lock.json* ./
COPY prisma ./prisma
RUN npm install

COPY src ./src

ENV NODE_ENV=production
EXPOSE 8000

# Migrations run at container start. Postgres readiness is guaranteed by the compose
# healthcheck + depends_on condition, so this can't race the database coming up.
CMD ["sh", "-c", "npx prisma migrate deploy && node src/server.js"]
