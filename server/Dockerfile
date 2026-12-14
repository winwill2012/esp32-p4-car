FROM node:24-alpine
WORKDIR /app
COPY package.json package-lock.json ./
RUN npm ci --omit=dev --ignore-scripts
COPY webrtc.mjs environment.mjs ./
COPY web/rtc-index.html web/rtc.js web/rtc-*.js web/rtc-*.css web/style.css web/wl_car.png ./web/
USER node
CMD ["node", "webrtc.mjs"]
