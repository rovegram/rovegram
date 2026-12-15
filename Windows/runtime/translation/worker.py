"""Rovegram's portable, offline translation worker. Message text is never logged.

Models use Argos packages; inference uses CTranslate2 and SentencePiece.
The only network operation is a model installation command from the client.
Translation requests report missing model directions without sending their text.
"""
from __future__ import annotations
import argparse
import errno
from collections import OrderedDict
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import re
import shutil
import stat
import sys
import urllib.parse
import urllib.request
import zipfile

_worker_path = Path(__file__).resolve()
ROOT = (_worker_path.parents[3]
        if tuple(part.casefold() for part in _worker_path.parent.parts[-3:]) == ('modules', 'rovegram', 'translation')
        else _worker_path.parents[2])
MAX_ARCHIVE = 512 * 1024 * 1024
MAX_EXPANDED = 2 * 1024 * 1024 * 1024
MAX_TEXT = 32768
ALLOWED_HOSTS = {'argos-net.com', 'data.argosopentech.com'}


class MissingModels(ValueError):
    def __init__(self, codes, eligible=False):
        self.eligible = eligible
        super().__init__('model-missing')
        self.codes = tuple(codes)


def emit(value):
    print(json.dumps(value, ensure_ascii=False), flush=True)


def catalog():
    values = json.loads(Path(__file__).with_name('catalog.json').read_text('utf-8'))
    result = {}
    for item in values:
        source, target = item['from_code'], item['to_code']
        code = source + '_' + target
        if not re.fullmatch(r'[a-z]{2,3}_[a-z]{2,3}', code):
            continue
        result[code] = item
    return result


def model_dir(data, code):
    if not re.fullmatch(r'[a-z]{2,3}_[a-z]{2,3}', code):
        raise ValueError('invalid-model')
    result = checked_path(data, data / 'models' / code)
    if not result.is_relative_to(data.resolve()):
        raise ValueError('model-outside-data-directory')
    return result


def checked_path(data, path):
    base = data.resolve()
    candidate = Path(os.path.abspath(path))
    if not candidate.is_relative_to(base) or candidate == base:
        raise ValueError('unsafe-path')
    for parent in (candidate, *candidate.parents):
        if parent == base:
            break
        attributes = getattr(parent.lstat(), 'st_file_attributes', 0) if parent.exists() else 0
        if parent.is_symlink() or attributes & getattr(stat, 'FILE_ATTRIBUTE_REPARSE_POINT', 0):
            raise ValueError('unsafe-path')
    if not candidate.resolve().is_relative_to(base):
        raise ValueError('unsafe-path')
    return candidate


def require_space(path, size):
    if shutil.disk_usage(path).free < size + 64 * 1024 * 1024:
        raise ValueError('disk-full')


def cleanup(data, code):
    model_dir(data, code)
    for suffix in ('.partial', '.staging'):
        path = checked_path(data, data / 'downloads' / (code + suffix))
        if path.is_dir():
            shutil.rmtree(path)
        else:
            path.unlink(missing_ok=True)


def installed_bytes(path):
    return sum(item.stat().st_size for item in path.rglob('*') if item.is_file() and not item.is_symlink())


def package_root(path):
    for metadata in path.rglob('metadata.json'):
        parent = metadata.parent
        if (parent / 'model' / 'model.bin').is_file() and any(
                (parent / name).is_file() for name in ('sentencepiece.model', 'bpe.model')):
            return parent
    return None


def safe_extract(archive, destination):
    with zipfile.ZipFile(archive) as bundle:
        entries = bundle.infolist()
        if len(entries) > 10000 or sum(e.file_size for e in entries) > MAX_EXPANDED:
            raise ValueError('model-too-large')
        require_space(destination, sum(e.file_size for e in entries))
        for entry in entries:
            name = entry.filename.replace('\\', '/')
            path = PurePosixPath(name)
            if (path.is_absolute() or '..' in path.parts or ':' in name
                    or ((entry.external_attr >> 16) & 0o170000) == 0o120000):
                raise ValueError('unsafe-archive')
            target = destination.joinpath(*path.parts).resolve()
            if not target.is_relative_to(destination.resolve()):
                raise ValueError('unsafe-archive')
        bundle.extractall(destination)


def install(data, code):
    item = catalog()[code]
    target = model_dir(data, code)
    if package_root(target):
        emit({'status': 'installed', 'code': code})
        return
    downloads = checked_path(data, data / 'downloads')
    if not downloads.is_relative_to(data.resolve()):
        raise ValueError('downloads-outside-data-directory')
    downloads.mkdir(parents=True, exist_ok=True)
    archive = checked_path(data, downloads / (code + '.partial'))
    staging = checked_path(data, downloads / (code + '.staging'))
    if not archive.is_relative_to(data.resolve()) or not staging.is_relative_to(data.resolve()):
        raise ValueError('download-outside-data-directory')
    urls = list(item['links'])
    for url in list(urls):
        filename = urllib.parse.urlsplit(url).path.rsplit('/', 1)[-1]
        urls.append('https://data.argosopentech.com/argospm/v1/' + filename)
    error = None
    for url in urls:
        parsed = urllib.parse.urlsplit(url)
        if parsed.scheme != 'https' or parsed.hostname not in ALLOWED_HOSTS:
            continue
        try:
            # The primary model host rejects Python's default user agent.
            # Identify this downloader instead of silently falling back to a
            # much slower mirror for every first-use translation.
            request = urllib.request.Request(url, headers={
                'User-Agent': 'Rovegram/0.2 Windows model downloader',
            })
            with urllib.request.urlopen(request, timeout=45) as response, archive.open('wb') as output:
                final_url = urllib.parse.urlsplit(response.geturl())
                if final_url.scheme != 'https' or final_url.hostname not in ALLOWED_HOSTS:
                    raise ValueError('untrusted-model-source')
                total = int(response.headers.get('Content-Length', 0))
                if total > MAX_ARCHIVE:
                    raise ValueError('model-too-large')
                require_space(data, total or MAX_ARCHIVE)
                count = 0
                while block := response.read(256 * 1024):
                    count += len(block)
                    if count > MAX_ARCHIVE:
                        raise ValueError('model-too-large')
                    output.write(block)
                    emit({'status': 'downloading', 'code': code, 'bytes': count, 'total': total})
                if total and count != total:
                    raise ValueError('incomplete-download')
            error = None
            break
        except (OSError, ValueError) as exc:
            if (isinstance(exc, OSError) and exc.errno == errno.ENOSPC) or str(exc) == 'disk-full':
                archive.unlink(missing_ok=True)
                raise ValueError('disk-full') from None
            error = type(exc).__name__
    if error or not archive.exists():
        archive.unlink(missing_ok=True)
        raise ValueError('download-failed')
    try:
        emit({'status': 'installing', 'code': code})
        if staging.exists():
            shutil.rmtree(staging)
        staging.mkdir()
        safe_extract(archive, staging)
        package = package_root(staging)
        if not package:
            raise ValueError('invalid-package')
        metadata = json.loads((package / 'metadata.json').read_text('utf-8'))
        if metadata['from_code'] + '_' + metadata['to_code'] != code:
            raise ValueError('wrong-language-pair')
        with archive.open('rb') as source:
            digest = hashlib.file_digest(source, 'sha256').hexdigest()
        (staging / 'rovegram-model.json').write_text(json.dumps({
            'source': url, 'sha256': digest, 'code': code}), 'utf-8')
        target.parent.mkdir(parents=True, exist_ok=True)
        if target.exists():
            shutil.rmtree(target)
        staging.replace(target)
    finally:
        archive.unlink(missing_ok=True)
        if staging.exists():
            shutil.rmtree(staging)
    emit({'status': 'installed', 'code': code})


class BPETokenizer:
    """Argos' Moses normalization and BPE segmentation, with bounded word cache."""
    def __init__(self, package):
        from sacremoses import MosesTokenizer, MosesDetokenizer, MosesPunctNormalizer
        from rove_bpe import BPE
        metadata = json.loads((package / 'metadata.json').read_text('utf-8'))
        self.tokenizer = MosesTokenizer(metadata['from_code'])
        self.detokenizer = MosesDetokenizer(metadata['to_code'])
        self.normalizer = MosesPunctNormalizer(metadata['from_code'])
        with (package / 'bpe.model').open(encoding='utf-8') as codes:
            self.bpe = BPE(codes)

    def encode(self, text, out_type=str):
        if len(self.bpe.cache) > 8192:
            self.bpe.cache.clear()
        return self.bpe.segment_tokens(self.tokenizer.tokenize(self.normalizer.normalize(text)))

    def decode_pieces(self, tokens):
        return self.detokenizer.detokenize(' '.join(tokens).replace('@@ ', '').split(' '))


class Engine:
    def __init__(self, data):
        self.data = data
        self.models = OrderedDict()
        self.cache = OrderedDict()
        self.cache_bytes = 0
        self.identifier = None

    def detect(self, text):
        if self.identifier is None:
            from py3langid.langid import LanguageIdentifier, MODEL_FILE
            self.identifier = LanguageIdentifier.from_model_file(MODEL_FILE, norm_probs=True)
        return self.identifier.classify(text)[0]

    def download_eligible(self, text):
        clean = re.sub(r"https?://\S+|www\.\S+|@\w+", "", text)
        letters = sum(c.isalpha() for c in clean)
        if letters < 24:
            return False
        try:
            if self.identifier is None:
                self.detect(clean)
            return self.identifier.classify(clean)[1] >= 0.95
        except (ImportError, ValueError):
            return False

    def load(self, code):
        if code in self.models:
            self.models.move_to_end(code)
            return self.models[code]
        package = package_root(model_dir(self.data, code))
        if not package:
            raise ValueError('model-missing')
        import ctranslate2
        import sentencepiece
        # One active translation; at most two models for a pivot. Evict before load.
        while len(self.models) >= 2:
            _, (old, _) = self.models.popitem(last=False)
            old.unload_model()
        translator = ctranslate2.Translator(str(package / 'model'), device='cpu',
                                             compute_type='int8', inter_threads=1,
                                             intra_threads=2)
        tokenizer = (sentencepiece.SentencePieceProcessor(model_proto=(package / 'sentencepiece.model').read_bytes())
                     if (package / 'sentencepiece.model').is_file() else BPETokenizer(package))
        self.models[code] = (translator, tokenizer)
        return translator, tokenizer

    def translate_pair(self, text, code):
        translator, tokenizer = self.load(code)
        # Preserve paragraph boundaries; bounded token batches keep long input safe.
        output = []
        for paragraph in text.split('\n'):
            tokens = tokenizer.encode(paragraph, out_type=str)
            if not tokens:
                output.append(paragraph)
                continue
            translated = []
            for start in range(0, len(tokens), 160):
                result = translator.translate_batch([tokens[start:start + 160]],
                    beam_size=2, max_decoding_length=320)[0]
                translated.append(tokenizer.decode_pieces(result.hypotheses[0]).replace('▁', ' ').strip())
            output.append(' '.join(translated))
        return '\n'.join(output)

    def translate(self, text, target, source=None):
        if not isinstance(text, str) or len(text) > MAX_TEXT or not text.strip():
            raise ValueError('invalid-text')
        if not re.fullmatch(r'[a-z]{2,3}', target):
            raise ValueError('invalid-language')
        key = (source, target, text)
        if key in self.cache:
            self.cache.move_to_end(key)
            return self.cache[key]
        source = source or self.detect(text)
        if source == target:
            return text
        direct = source + '_' + target
        installed = lambda code: bool(package_root(model_dir(self.data, code)))
        pivot = [source + '_en', 'en_' + target] if source != 'en' and target != 'en' else []
        available = catalog()
        if installed(direct):
            route = [direct]
        elif pivot and all(installed(code) for code in pivot):
            route = pivot
        elif direct in available:
            route = [direct]
        elif pivot and all(code in available for code in pivot):
            route = pivot
        else:
            raise ValueError('unsupported-language')
        missing = [code for code in route if not installed(code)]
        if missing:
            raise MissingModels(missing, self.download_eligible(text))
        translated = text
        for code in route:
            translated = self.translate_pair(translated, code)
        size = len(text.encode('utf-8')) + len(translated.encode('utf-8'))
        self.cache[key] = translated
        self.cache_bytes += size
        while len(self.cache) > 256 or self.cache_bytes > 2 * 1024 * 1024:
            old_key, value = self.cache.popitem(last=False)
            self.cache_bytes -= len(old_key[2].encode('utf-8')) + len(value.encode('utf-8'))
        return translated


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--data', required=True)
    parser.add_argument('--install')
    parser.add_argument('--remove')
    parser.add_argument('--cleanup')
    parser.add_argument('--list', action='store_true')
    args = parser.parse_args()
    data = Path(args.data).resolve()
    if not data.is_relative_to(ROOT) or data == ROOT:
        raise ValueError('data-outside-portable-directory')
    data.mkdir(parents=True, exist_ok=True)
    os.environ['TMP'] = os.environ['TEMP'] = str(data)
    os.environ['PYTHONDONTWRITEBYTECODE'] = '1'
    if args.install or args.remove or args.cleanup:
        code = args.install or args.remove or args.cleanup
        try:
            if args.install:
                install(data, code)
            elif args.cleanup:
                cleanup(data, code)
                emit({'status': 'cleaned', 'code': code})
            else:
                target = model_dir(data, code)
                if target.exists():
                    shutil.rmtree(target)
                emit({'status': 'removed', 'code': code})
        except Exception as exc:
            reason = ('disk-full' if str(exc) == 'disk-full' or
                      (isinstance(exc, OSError) and exc.errno == errno.ENOSPC) else 'operation-failed')
            emit({'status': 'error', 'code': code, 'reason': reason})
            return 1
    elif args.list:
        emit({'models': [{ 'code': code,
            'name': item['from_name'] + ' → ' + item['to_name'],
            'installed': bool(package_root(model_dir(data, code))),
            'bytes': installed_bytes(model_dir(data, code)) }
            for code, item in catalog().items()]})
    else:
        engine = Engine(data)
        for line in sys.stdin:
            request = {}
            try:
                if len(line) > 256 * 1024:
                    raise ValueError('request-too-large')
                request = json.loads(line)
                translated = engine.translate(request['text'], request['to'], request.get('from'))
                emit({'id': request['id'], 'text': translated})
            except Exception as exc:
                known = str(exc) if isinstance(exc, ValueError) else 'engine-error'
                result = {'id': request.get('id', 0), 'error': known if known in {
                    'model-missing', 'invalid-text', 'invalid-language', 'unsupported-language'} else 'engine-error'}
                if isinstance(exc, MissingModels):
                    result['downloadEligible'] = exc.eligible
                    result['models'] = list(exc.codes)
                emit(result)


if __name__ == '__main__':
    sys.stdout.reconfigure(encoding='utf-8')
    sys.stdin.reconfigure(encoding='utf-8')
    try:
        sys.exit(main() or 0)
    except Exception:
        emit({'status': 'error'})
        sys.exit(1)
