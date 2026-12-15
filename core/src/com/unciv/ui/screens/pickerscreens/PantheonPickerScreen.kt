package com.unciv.ui.screens.pickerscreens

import com.unciv.GUI
import com.unciv.logic.civilization.Civilization
import com.unciv.logic.multiplayer.SimultaneousTurnStateAction
import com.unciv.models.ruleset.Belief
import com.unciv.models.ruleset.BeliefType
import com.unciv.models.ruleset.unique.GameContext
import com.unciv.models.ruleset.unique.UniqueType
import com.unciv.models.translations.tr
import com.unciv.view.GameView

class PantheonPickerScreen(
    choosingCiv: Civilization
) : ReligionPickerScreenCommon(choosingCiv) {
    private var selectedPantheon: Belief? = null
    private val selection = Selection()

    init {
        topTable.defaults().pad(10f).fillX()

        for (belief in ruleset.beliefs.values) {
            if (belief.type != BeliefType.Pantheon) continue
            val beliefButton = getBeliefButton(belief, withTypeLabel = false)
            if (choosingCiv.religionManager.getReligionWithBelief(belief) == null && beliefIsAllowed(belief, choosingCiv)) {
                beliefButton.onClickSelect(selection, belief) {
                    selectedPantheon = belief
                    pick("Follow [${belief.name}]".tr())
                }
            } else {
                beliefButton.disable(redDisableColor)
            }
            topTable.add(beliefButton).row()
        }

        setOKActionWithResult("Choose a pantheon") {
            if (choosingCiv.gameInfo.isAuthoritativeTurnsClient()) {
                val worldScreen = GUI.getWorldScreen()
                if (!worldScreen.canSubmitAuthoritativeIntent) return@setOKActionWithResult false
                val view = GameView(choosingCiv.gameInfo, choosingCiv).civView
                view.tryChoosePantheon(selectedPantheon?.name ?: return@setOKActionWithResult false)
            } else {
                GUI.getWorldScreen().runAndRecordSimultaneousGameStateChange(SimultaneousTurnStateAction.Pantheon) {
                    choosingCiv.religionManager.chooseBeliefs(
                        listOf(selectedPantheon!!),
                        useFreeBeliefs = choosingCiv.religionManager.usingFreeBeliefs()
                    )
                }
                true
            }
        }
    }
    fun beliefIsAllowed(belief: Belief, choosingCiv: Civilization): Boolean {
        if (belief.getMatchingUniques(UniqueType.OnlyAvailable, GameContext.IgnoreConditionals)
                .any { !it.conditionalsApply(choosingCiv.state) })
            return false
        if (belief.getMatchingUniques(UniqueType.Unavailable, choosingCiv.state).any())
            return false
        return true
    }
}
