package ru.partsflow.intake;

import java.util.Objects;

/**
 * Поколение, для которого в форме введён рестайлинг. Пустой идентификатор
 * означает, что справочник телефона не нашёл поколение. У прежних клиентов
 * отсутствует сам контекст: они передают только свободный текст.
 */
public record RestylingContext(Long generationId) {
    static String forGeneration(String word, RestylingContext observed, Long actualGeneration) {
        if (observed != null && !Objects.equals(observed.generationId(), actualGeneration)) {
            return null;
        }
        return DonorEditService.text(word);
    }
}
