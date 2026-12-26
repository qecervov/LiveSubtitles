"""Package the portable app from an explicit file list."""
import argparse
from hashlib import sha256
from pathlib import Path
from zipfile import ZipFile, ZipInfo, ZIP_DEFLATED, ZIP_STORED

ROOT = Path(__file__).resolve().parents[1]
SERVER = ('app.py', 'desktop.py', 'engine.py', 'media.py', 'streaming.py', 'requirements.txt', 'start.ps1')
DESKTOP = (
    'App.xaml', 'App.xaml.cs', 'CaptionWindow.cs', 'LiveSubtitles.csproj', 'LiveSubtitles.ico',
    'LocalEngine.cs', 'MainWindow.xaml', 'MainWindow.xaml.cs', 'Preferences.cs', 'ProcessAudio.cs',
    'ProcessJob.cs', 'README.md', 'package.py',
)


def package(output, exe, dotnet):
    output.mkdir(parents=True, exist_ok=True)
    from xml.etree import ElementTree
    version = ElementTree.parse(ROOT / 'desktop/LiveSubtitles.csproj').findtext('.//Version')
    name = f'LiveSubtitles-Desktop-v{version}-Windows-x64'
    extension = ROOT / 'extension'
    files = [(f'server/{name}', ROOT / 'server' / name) for name in SERVER]
    files.extend((f'extension/{file.name}', file) for file in sorted(extension.iterdir())
                 if file.is_file() and file.suffix in ('.html', '.css', '.js', '.json'))
    files.extend((f'desktop/{name}', ROOT / 'desktop' / name) for name in DESKTOP)
    files.extend([
        ('LiveSubtitles.exe', exe), ('README.md', ROOT / 'desktop/README.md'), ('LICENSE', ROOT / 'LICENSE'),
        ('THIRD_PARTY_NOTICES.md', ROOT / 'THIRD_PARTY_NOTICES.md'),
        ('licenses/DOTNET-LICENSE.txt', dotnet / 'LICENSE.txt'),
        ('licenses/DOTNET-NOTICES.txt', dotnet / 'ThirdPartyNotices.txt'),
        ('licenses/NAudio-LICENSE.txt', ROOT / 'desktop/NAudio-LICENSE.txt'),
    ])
    files.append(('desktop/NAudio-LICENSE.txt', ROOT / 'desktop/NAudio-LICENSE.txt'))
    archive = output / (name + '.zip')
    with ZipFile(archive, 'w') as zipped:
        for relative, file in sorted(files):
            entry = ZipInfo(f'{name}/{relative}', (2026, 1, 1, 0, 0, 0))
            entry.compress_type = ZIP_STORED if relative.endswith('.exe') else ZIP_DEFLATED
            zipped.writestr(entry, file.read_bytes())
    with ZipFile(archive) as zipped:
        if zipped.testzip():
            raise ValueError('Invalid archive.')
    (output / 'SHA256SUMS.txt').write_text(f'{sha256(archive.read_bytes()).hexdigest()}  {archive.name}\n', encoding='ascii')
    print(archive)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output-dir', type=Path, required=True)
    parser.add_argument('--exe', type=Path, required=True)
    parser.add_argument('--dotnet', type=Path, required=True)
    args = parser.parse_args()
    package(args.output_dir, args.exe, args.dotnet)
