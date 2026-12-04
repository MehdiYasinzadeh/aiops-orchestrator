package ir.mehdiyasinzadeh.aiops.rca;

import java.util.List;

/** Port to the layer-2 language model. Implementations return the model's raw text reply. */
public interface RcaModel {

    String complete(List<ChatTurn> conversation);
}
