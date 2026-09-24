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

# Run as an unprivileged user.
#
# The node images already ship a `node` user at uid/gid 1000, which is exactly the host
# user on the machine this runs on. That coincidence is what makes the dev workflow
# work: authoring a migration bind-mounts ./prisma into the container, so running as
# root there means every generated migration lands on the host owned by root and the
# next run fails with a permission error that has nothing to do with the migration.
#
# It also matters on its own terms. This process will eventually relay a child's
# microphone audio; it should not be doing that as root inside its container.
# The COPY steps above ran as root, so the chown has to happen before dropping.
RUN chown -R node:node /app
USER node

ENV NODE_ENV=production
EXPOSE 8000

# Migrations run at container start. Postgres readiness is guaranteed by the compose
# healthcheck + depends_on condition, so this can't race the database coming up.
CMD ["sh", "-c", "npx prisma migrate deploy && node src/server.js"]
