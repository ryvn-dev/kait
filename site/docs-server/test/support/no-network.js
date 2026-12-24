// Loaded into a server process before its own code (node --import): every way out of the process, fetch included,
// goes through one of these methods, and each ends the process with exit code 86.

import { Socket as DatagramSocket } from 'node:dgram';
import { Server, Socket } from 'node:net';

function refuse(what) {
    return () => {
        process.stderr.write(`network use: ${what}\n`);
        process.exit(86);
    };
}

Socket.prototype.connect = refuse('connect');
Server.prototype.listen = refuse('listen');
DatagramSocket.prototype.bind = refuse('udp bind');
DatagramSocket.prototype.send = refuse('udp send');
