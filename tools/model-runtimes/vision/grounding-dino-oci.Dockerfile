# Official Python 3.12 slim, linux/amd64. The image contains no model or credentials.
FROM python@sha256:4a68d3169325c47e1bafbb86425220f03fbdff6f079a419e8d39407183288217

ENV PIP_DISABLE_PIP_VERSION_CHECK=1 PYTHONDONTWRITEBYTECODE=1
RUN python -m pip install --no-cache-dir --no-deps \
      --index-url https://download.pytorch.org/whl/cpu 'torch==2.15.0+cpu' 'torchvision==0.29.2+cpu' \
 && python -m pip install --no-cache-dir --index-url https://pypi.org/simple \
      'torch==2.15.0+cpu' 'transformers==5.23.0' 'pillow==13.0.0' \
      'tokenizers==0.23.3' 'safetensors==0.8.0' 'numpy==2.5.4' \
      'huggingface-hub==2.4.0' 'packaging==26.3' 'pyyaml==6.0.3' 'regex==2026.11.9' \
      'typer==0.29.1' 'tqdm==4.70.1' 'filelock==4.2.10' \
      'typing-extensions==4.16.0' 'sympy==1.14.0' 'networkx==3.7' \
      'jinja2==3.1.6' 'fsspec==2026.9.0' \
 && python -c 'import torch, transformers; assert torch.__version__ == "2.15.0+cpu"; assert transformers.__version__ == "5.23.0"'
