FROM node:24-alpine
WORKDIR /app
COPY package.json package-lock.json ./
RUN npm ci --omit=dev --ignore-scripts
COPY webrtc.mjs environment.mjs ./
USER node
CMD ["node", "webrtc.mjs"]
