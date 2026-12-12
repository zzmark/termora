FROM alpine:3.19
RUN apk add --no-cache openssh-server openssh-sftp-server openssh-keygen openssh-client
COPY entrypoint.sh /usr/local/bin/entrypoint.sh
RUN sed -i 's/\r$//' /usr/local/bin/entrypoint.sh && chmod +x /usr/local/bin/entrypoint.sh
EXPOSE 2222
ENTRYPOINT ["/usr/local/bin/entrypoint.sh"]
