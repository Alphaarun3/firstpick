# Laya decision model (laya-serve) for FirstPick, CPU only. No GPU needed.
FROM python:3.12-slim

# CPU build of torch first, so pip doesn't pull the multi-GB CUDA wheels.
RUN pip install --no-cache-dir torch --index-url https://download.pytorch.org/whl/cpu \
 && pip install --no-cache-dir "laya[serve]==0.6.0"

RUN useradd -m laya && mkdir -p /home/laya/.cache/huggingface && chown -R laya:laya /home/laya/.cache
USER laya
ENV HF_HOME=/home/laya/.cache/huggingface \
    LAYA_HOST=0.0.0.0 \
    LAYA_PORT=8900 \
    LAYA_THREADS=4
EXPOSE 8900
CMD ["laya-serve"]
