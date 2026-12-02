FROM python:3.13.11-slim-bookworm@sha256:20080e807bfc404f8450b185cf0fc95d553462673598549613735f70a5b4d5d0
WORKDIR /app
COPY receiver.py .
EXPOSE 8090
CMD ["python", "receiver.py"]
