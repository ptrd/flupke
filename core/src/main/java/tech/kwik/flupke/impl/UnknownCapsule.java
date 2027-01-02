/*
 * Copyright © 2026, 2027 Peter Doornbosch
 *
 * This file is part of Flupke, a HTTP3 Java client and server library.
 *
 * Flupke is free software: you can redistribute it and/or modify it under
 * the terms of the GNU Lesser General Public License as published by the
 * Free Software Foundation, either version 3 of the License, or (at your option)
 * any later version.
 *
 * Flupke is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
 * FITNESS FOR A PARTICULAR PURPOSE. See the GNU Lesser General Public License for
 * more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with this program. If not, see <http://www.gnu.org/licenses/>.
 */
package tech.kwik.flupke.impl;

import tech.kwik.flupke.core.Capsule;

import java.io.IOException;
import java.io.OutputStream;

public class UnknownCapsule implements Capsule {

    private final long type;

    public UnknownCapsule(long type) {
        this.type = type;
    }

    @Override
    public int write(OutputStream outputStream) throws IOException {
        throw new IOException("Unknown capsule type, cannot write");
    }

    @Override
    public long getType() {
        return type;
    }
}
