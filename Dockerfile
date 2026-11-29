FROM python:3.11-slim

WORKDIR /app

COPY relay/requirements.txt ./relay/requirements.txt
RUN pip install --no-cache-dir -r relay/requirements.txt

COPY relay/server.py ./relay/server.py
COPY app/src/main/assets/index.html ./app/src/main/assets/index.html

EXPOSE 8080

CMD ["python", "relay/server.py"]
