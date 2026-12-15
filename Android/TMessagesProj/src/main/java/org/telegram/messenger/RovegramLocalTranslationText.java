package org.telegram.messenger;

import org.telegram.tgnet.TLRPC;

/** Runtime marker: native rendering, without persisting local translated text in message custom_params. */
public final class RovegramLocalTranslationText extends TLRPC.TL_textWithEntities {}
