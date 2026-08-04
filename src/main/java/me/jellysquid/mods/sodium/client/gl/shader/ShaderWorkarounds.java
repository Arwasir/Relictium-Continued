// Copyright 2020 Grondag
//
//   Licensed under the Apache License, Version 2.0 (the "License");
//   you may not use this file except in compliance with the License.
//   You may obtain a copy of the License at
//
//       http://www.apache.org/licenses/LICENSE-2.0
//
//   Unless required by applicable law or agreed to in writing, software
//   distributed under the License is distributed on an "AS IS" BASIS,
//   WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
//   See the License for the specific language governing permissions and
//   limitations under the License.

package me.jellysquid.mods.sodium.client.gl.shader;

import org.lwjgl.opengl.GL20;

import java.nio.ByteBuffer;

/**
 * Contains a workaround for a crash in nglShaderSource on some AMD drivers. Copied from the following Canvas commit:
 * https://github.com/grondag/canvas/commit/820bf754092ccaf8d0c169620c2ff575722d7d96
 */
class ShaderWorkarounds {
	/**
	 * Wrapper around {@link GL20#glShaderSource(int, CharSequence)} with exception handling
	 * for driver bugs on some AMD hardware that can cause access violations.
	 *
	 * <p>Hat tip to fewizz for the find and the fix.
	 */
	static void safeShaderSource(int glId, CharSequence source) {
		try {
			GL20.glShaderSource(glId, source);
		} catch (Exception e) {
			// Retry with string conversion as some drivers fail on direct CharSequence
			try {
				GL20.glShaderSource(glId, source.toString());
			} catch (Exception retry) {
				throw new RuntimeException("Failed to set shader source for shader " + glId, retry);
			}
		}
	}
}
