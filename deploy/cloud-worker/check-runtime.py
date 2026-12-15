"""Validate the job service before running the sandboxed build probe."""
import pathlib
import socket
import urllib.request

assert not pathlib.Path('/opt/relay/data/relay.sqlite').exists()
assert not pathlib.Path('/var/run/docker.sock').exists()
cgroup = pathlib.Path('/proc/self/cgroup').read_text().strip().split('::')[-1].strip('/')
assert int((pathlib.Path('/sys/fs/cgroup') / cgroup / 'memory.max').read_text()) == 1073741824
assert urllib.request.urlopen('https://api.github.com', timeout=10).status == 200
for address in [('169.254.169.254', 80), ('172.30.0.1', 8765)]:
    try:
        with socket.create_connection(address, timeout=3):
            raise AssertionError(f'Private connection succeeded: {address}')
    except OSError:
        pass
print('Runtime isolation and network checks passed.')
