FROM python:3.13-slim
RUN groupadd --system app && useradd --system --gid app app && mkdir /data && chown app:app /data
WORKDIR /app
COPY receiver.py /app/receiver.py
USER app
EXPOSE 8085
ENTRYPOINT ["python", "/app/receiver.py"]
