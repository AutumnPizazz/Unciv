package com.unciv.ui.screens.cityscreen

import com.unciv.ui.screens.basescreen.BaseScreen
import com.badlogic.gdx.scenes.scene2d.Touchable
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.scenes.scene2d.ui.Table
import com.badlogic.gdx.scenes.scene2d.ui.TextButton
import com.badlogic.gdx.utils.Align
import com.unciv.logic.map.tile.Tile
import com.unciv.ui.objectdescriptions.TileDescription
import com.unciv.models.stats.Stat
import com.unciv.models.stats.Stats
import com.unciv.models.ruleset.unique.UniqueType
import com.unciv.ui.audio.SoundPlayer
import yairm210.purity.annotations.Readonly
import com.unciv.ui.components.extensions.darken
import com.unciv.ui.components.extensions.disable
import com.unciv.ui.components.extensions.isEnabled
import com.unciv.ui.components.extensions.toLabel
import com.unciv.ui.components.extensions.toTextButton
import com.unciv.ui.components.input.KeyboardBinding
import com.unciv.ui.components.input.onActivation
import com.unciv.ui.components.input.onClick
import com.unciv.ui.components.widgets.BasicTileInfo
import com.unciv.ui.popups.AnimatedMenuPopup
import com.unciv.ui.popups.AnimatedMenuPopup.Companion.addContextMenu
import com.unciv.utils.Log
import com.unciv.view.CityView
import com.unciv.view.ForeignCityView
import com.unciv.view.TileView
import kotlin.math.roundToInt
import yairm210.purity.annotations.LocalState

class CityScreenTileTable(
    private val cityScreen: CityScreen,
    override val cityView: CityView = cityScreen.cityView
) : BasicTileInfo(
    cityScreen, cityView.viewingCiv(),
    cityView,
    cityScreen.isSpying,
    "CityScreen/CityScreenTileTable/InnerTable", 2f, "CityScreen/CityScreenTileTable/Background"
) {
    // For pick-up by UiElementDocsWriter
    // skinStrings.getUiBackground("CityScreen/CityScreenTileTable/InnerTable")
    // skinStrings.getUiBackground("CityScreen/CityScreenTileTable/Background")

    override fun Table.addAdditionalContent(tileView: TileView) {
        val autoLock = "Auto-Lock".toTextButton()
        autoLock.color = if (cityView.getCity().autoLockTiles) BaseScreen.skin.getColor("selection") else Color.WHITE
        autoLock.isEnabled = cityScreen.canChangeState || cityScreen.canSubmitAuthoritativeIntent
        autoLock.onActivation {
            cityView.toggleAutoLockTiles()
            cityScreen.updateAsync()
        }
        add(autoLock).row()

        val selectedTile = cityView.getTile(tileView)
        if (canClaimTile(selectedTile)) {
            val claim = "Claim tile".toTextButton()
            claim.isEnabled = cityScreen.canChangeState || cityScreen.canSubmitAuthoritativeIntent
            claim.onActivation(binding = KeyboardBinding.ClaimTile) {
                claim.disable()
                cityScreen.claimTile(selectedTile)
            }
            add(claim).row()
        }

        if (cityView.canBuyTile(tileView))
            addBuyTileButton(tileView)

        addClickableCityReference(tileView.owningCity(), "Owned")
        addClickableCityReference(tileView.getWorkingCity(), "Worked")

        if (cityView.isWorked(tileView)) {
            if (tileView.isLocked())
                addLockOrUnlockButton(tileView, "Unlock", CityView::tryUnlockTile)
            else
                addLockOrUnlockButton(tileView, "Lock", CityView::tryLockTile)
        }

        if (tileView.isCityCenter()) {
            val otherCityView = tileView.owningCity()?.tryGetCityView()
            if (otherCityView != null && otherCityView != cityView)
                add("Move to city".toTextButton().onClick { jumpToCity(otherCityView) })
        }
    }

    private fun Table.addBuyTileButton(tileView: TileView) {
        val goldCostOfTile = cityView.getGoldCostOfTile(tileView)
        val buyTileButton = "Buy for [$goldCostOfTile] gold".toTextButton()
        buyTileButton.onActivation(binding = KeyboardBinding.BuyTile) {
            buyTileButton.disable()
            cityScreen.askToBuyTile(tileView)
        }
        buyTileButton.addContextMenu { TileBuyMenu(buyTileButton) }
        buyTileButton.isEnabled = (cityScreen.canChangeState || cityScreen.canSubmitAuthoritativeIntent) &&
            cityView.viewingCiv().hasStatToBuy(Stat.Gold, goldCostOfTile)
        add(buyTileButton).padTop(5f).row()
    }

    private fun Table.addLockOrUnlockButton(tileView: TileView, label: String, action: CityView.(TileView) -> Boolean) {
        val lockButton = label.toTextButton()
        lockButton.onClick {
            cityView.action(tileView)
            update(tileView)
            cityScreen.updateAsync()
        }
        if (!cityScreen.canChangeState && !cityScreen.canSubmitAuthoritativeIntent) lockButton.disable()
        add(lockButton).padTop(5f).row()
    }

    private fun Table.addClickableCityReference(otherCity: ForeignCityView?, ref: String) {
        if (otherCity == null) return
        val label = "$ref by [${otherCity.name}]".toLabel()
        add(label).row()
        val otherCityView = otherCity.tryGetCityView() ?: return
        if (otherCityView == cityView) return
        label.onClick { jumpToCity(otherCityView) }
    }

    private fun jumpToCity(otherCityView: CityView) {
        cityScreen.game.replaceCurrentScreen { CityScreen(otherCityView) }
    }

    /** Checks if a tile can be claimed by this city.
     * A tile is claimable if:
     * - It is owned by another city of the same civilization
     * - It is adjacent to this city
     * - It is not a city center
     * - It is not in the first ring of either city (distance 1 from city center)
     * - It is within the claim range for both cities (both city work ranges)
     * - It does not have an improvement created by CreatesOneImprovement
     * - The ruleset allows tile claiming (ModOptions.AllowTileClaim)
     */
    @Readonly
    private fun canClaimTile(tile: Tile): Boolean {
        val owningCity = tile.getCity()
        val city = cityView.getCity()
        return when {
            owningCity == null -> false
            owningCity.civ != city.civ -> false
            owningCity == city -> false
            tile.isCityCenter() -> false
            city.expansion.isFirstRingTile(tile) -> false
            owningCity.expansion.isFirstRingTile(tile) -> false
            !city.expansion.isWithinClaimRange(tile) -> false
            !owningCity.expansion.isWithinClaimRange(tile) -> false
            tile.improvementCreatedByCreatesOneImprovement != null -> false
            !city.civ.gameInfo.ruleset.modOptions.hasUnique(UniqueType.AllowTileClaim) -> false
            else -> tile.neighbors.any { it.getCity() == city }
        }
    }

    private inner class TileBuyMenu(buyTileButton: TextButton) : AnimatedMenuPopup(stage, buyTileButton) {
        override fun createContentTable(): Table? {
            val maxRing = cityView.getWorkRange()
            val rings = List(maxRing + 1) { getBuyableTiles(it) }  // one flood per ring. Includes radius 0, always empty, and 1, almost always empty.
            if (rings.last().size < 2) return null
            return super.createContentTable()!!.apply {
                add("Currently you have [${cityView.viewingCiv().gold}] [Gold].".toLabel(alignment = Align.center)).growX().row()
                for (ring in 0..maxRing) {
                    val tiles = rings[ring]
                    if (tiles.isEmpty() || ring > 0 && tiles.size == rings[ring - 1].size) continue
                    val cost = getCost(tiles)
                    val text = "Buy [${tiles.size}] tiles in ring [$ring] for [$cost][${Stat.Gold.character}]"
                    val button = getButton(text, KeyboardBinding.None) { buyRing(ring) }
                    button.isDisabled = (!cityScreen.canChangeState && !cityScreen.canSubmitAuthoritativeIntent) ||
                        cost > cityView.viewingCiv().gold
                    add(button).row()
                }
            }
        }

        /** Unowned explored tiles within [ring] that this city can buy, in a valid buying order:
         *  those buyable now first, then those reachable only through tiles earlier in the list. */
        @Readonly private fun getBuyableTiles(ring: Int): Collection<TileView> {
            val candidates = cityView.getCenterTile().getExploredTilesInDistance(ring)
                .filter { it.getOwner() == null }.toSet() // flood-fillable area
            @LocalState
            val result = candidates.filterTo(LinkedHashSet()) { cityView.canBuyTile(it) } // part that can be bought immediately
            @LocalState
            val queue = ArrayDeque(result)
            while (true) {
                val tile = queue.removeFirstOrNull() ?: break
                for (neighbor in tile.getNeighbors())
                    if (neighbor in candidates && result.add(neighbor)) queue.add(neighbor)
            }
            return result
        }

        @Readonly private fun getCost(tiles: Collection<TileView>): Int {
            var extra = 0
            var total = 0
            val center = cityView.getCenterTile()
            for (tile in tiles) {
                total += cityView.getGoldCostOfTile(tile, extra)
                if (center.aerialDistanceTo(tile) > 1) extra++  // ring-1 purchases don't raise tilesClaimed()
            }
            return total
        }

        private fun buyRing(ring: Int) {
            val tiles = getBuyableTiles(ring)
            if (cityScreen.canSubmitAuthoritativeIntent) {
                if (cityView.tryBuyTiles(tiles))
                    SoundPlayer.playRepeated(Stat.Gold.purchaseSound, tiles.size.coerceAtMost(3))
                return
            }
            try {
                for (tileView in tiles) {
                    if (!cityView.tryBuyTile(tileView))
                        break
                }
            } catch (ex: Exception) { // Can't catch NotEnoughGoldToBuyTileException directly: declared inside method and thus invisible
                if (ex::class.simpleName != "NotEnoughGoldToBuyTileException") throw ex
                val loggableTiles = tiles.map { it.position() }
                val unbought = tiles.filter { it.getOwner() == null }.map { it.position() }
                Log.debug(
                    "TileBuyMenu could not buy all tiles it promised:\n\tTiles to buy = %s\n\tUnbought = %s, rest gold = %s",
                    loggableTiles, unbought, civView.gold
                )
            } finally {
                SoundPlayer.playRepeated(Stat.Gold.purchaseSound, tiles.size.coerceAtMost(3))
                cityScreen.game.replaceCurrentScreen { CityScreen(cityView) } // update doesn't redo the tiles
            }
        }
    }
}
